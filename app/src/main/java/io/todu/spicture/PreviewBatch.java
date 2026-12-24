package io.todu.spicture;

import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** 手动生成只派发少量在途请求。先处理未尝试的文件，再给失败项一次重试机会。 */
final class PreviewBatch {
    static final long TIMEOUT_MS = 30_000;
    private final Gallery g;
    private final Server server;
    private final int width;
    private final PreviewSlots slots;
    private final BooleanSupplier stopped;
    private final BlockingQueue<Attempt> completed = new LinkedBlockingQueue<>();
    private final LinkedHashSet<Attempt> running = new LinkedHashSet<>();

    PreviewBatch(Gallery g, Server server, int width, BooleanSupplier stopped) {
        this.g = g;
        this.server = server;
        this.width = width;
        slots = g.net.previews.slots;
        this.stopped = stopped;
    }

    int generate(List<Media> items, IntConsumer progress) throws InterruptedException {
        var retry = new ArrayDeque<Media>();
        int next = 0, done = 0, failed = 0;
        long units = 0;
        try {
            progress.accept(0);
            while (!stopped.getAsBoolean() && done < items.size()) {
                long revision = slots.revision();
                int limit = server.previewRate.visible(PreviewQueue.MAX_THREADS);
                var vm = Runtime.getRuntime();
                long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
                if (free < (48L << 20) || g.net.previews.videoPriority()) limit = 1;
                while (running.size() < limit && !stopped.getAsBoolean()) {
                    boolean second = next == items.size();
                    if (second && retry.isEmpty()) break;
                    Media item = second ? retry.getFirst() : items.get(next);
                    if (!slots.tryBatch(item.video(), limit)) {
                        // 视频解码器已满时用后面的图片补位，避免整排视频让其余线程空等。
                        if (second || !item.video()) break;
                        int photo = next + 1;
                        int end = Math.min(items.size(), next + 32);
                        while (photo < end && items.get(photo).video()) photo++;
                        if (photo == end || !slots.tryBatch(false, limit)) break;
                        java.util.Collections.swap(items, next, photo);
                        item = items.get(next);
                    }
                    if (second) retry.removeFirst();
                    else next++;
                    submit(item, second);
                }
                if (stopped.getAsBoolean()) break;
                Attempt finished = awaitResult(revision);
                if (finished == null) continue;
                boolean success = finished.success();
                // 首次失败先计半份，重试结束再计另一半。即使整批失败进度也会前进。
                if (!success && !finished.second) {
                    retry.addLast(finished.item);
                    units++;
                } else {
                    if (!success) failed++;
                    done++;
                    units += finished.second ? 1 : 2;
                }
                progress.accept((int) (50L * units / items.size()));
            }
        } finally {
            for (var attempt : running) attempt.cancel();
            g.generating.workers.purge();
        }
        return failed;
    }

    private void submit(Media item, boolean second) {
        Attempt attempt = null;
        try {
            attempt = new Attempt(item, second);
            running.add(attempt);
            g.generating.workers.execute(attempt.task);
        } catch (RuntimeException | Error failure) {
            if (attempt == null) slots.release(true, item.video());
            else attempt.cancel();
            throw failure;
        }
    }

    // 没有名额时等列表释放、用户修改并发数或最早的任务超时，不轮询空队列。
    private Attempt awaitResult(long revision) throws InterruptedException {
        Attempt result = completed.poll();
        if (result != null) {
            running.remove(result);
            return result;
        }
        if (running.isEmpty()) {
            slots.awaitChange(revision, TIMEOUT_MS);
        } else {
            Attempt oldest = running.iterator().next();
            long remaining = oldest.deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) oldest.cancel();
            else slots.awaitChange(revision, remaining);
        }
        return null;
    }

    private final class Attempt {
        final Media item;
        final boolean second;
        final long deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS;
        volatile boolean cancelled;
        final ReadCancellation read = new ReadCancellation(() -> cancelled || stopped.getAsBoolean()
                || SystemClock.elapsedRealtime() >= deadline);
        final FutureTask<Boolean> task;

        Attempt(Media item, boolean second) {
            this.item = item;
            this.second = second;
            task = new FutureTask<>(this::generateOne) {
                @Override protected void done() {
                    completed.offer(Attempt.this);
                    slots.release(true, item.video());
                }
            };
        }

        void cancel() {
            cancelled = true;
            task.cancel(true);
            g.generating.workers.remove(task);
            read.abort();
        }

        boolean success() throws InterruptedException {
            try {
                return task.get();
            } catch (ExecutionException | CancellationException failure) {
                return false;
            }
        }

        private boolean generateOne() {
            if (read.getAsBoolean()) return false;
            if (g.thumbnails.hasPreview(item)) return true;
            int edge = Tiles.remoteEdge(item, width, 0);
            var writer = g.thumbnails.writer(item, MediaLoad.name(item, edge));
            // 大图解码与网络读取重叠，沿用列表的双缓冲，不另起整文件下载。
            var readers = item.size >= (1L << 20) && PhotoBudget.parallelism() > 1
                    ? g.net.previews.readers : null;
            var bitmap = RemotePreview.decode(g, server, item, edge, read, () -> true, readers);
            if (bitmap == null) return false;
            try {
                if (read.getAsBoolean()) return false;
                if (!g.thumbnails.hasPreview(item)) writer.savePreview(bitmap, read);
                return g.thumbnails.hasPreview(item);
            } finally {
                bitmap.recycle();
            }
        }
    }
}
