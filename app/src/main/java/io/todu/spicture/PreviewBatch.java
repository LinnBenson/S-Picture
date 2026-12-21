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
    private static final long TIMEOUT_MS = 30_000;
    private final Gallery g;
    private final Server server;
    private final int width, threads;
    private final BooleanSupplier stopped;
    private final BlockingQueue<Attempt> completed = new LinkedBlockingQueue<>();
    private final LinkedHashSet<Attempt> running = new LinkedHashSet<>();

    PreviewBatch(Gallery g, Server server, int width, int threads, BooleanSupplier stopped) {
        this.g = g;
        this.server = server;
        this.width = width;
        this.threads = threads;
        this.stopped = stopped;
    }

    int generate(List<Media> items, IntConsumer progress) throws InterruptedException {
        var workers = Executors.newFixedThreadPool(threads, task -> new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            task.run();
        }, "AlbumThumbnail"));
        var retry = new ArrayDeque<Media>();
        int next = 0, done = 0, failed = 0;
        long units = 0;
        try {
            progress.accept(0);
            while (!stopped.getAsBoolean() && done < items.size()) {
                int limit = server.previewRate.visible(threads);
                var vm = Runtime.getRuntime();
                long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
                if (free < (48L << 20) || g.net.previews.videoPriority()) limit = 1;
                while (running.size() < limit && !stopped.getAsBoolean()) {
                    boolean second = next == items.size();
                    if (second && retry.isEmpty()) break;
                    var attempt = new Attempt(second ? retry.removeFirst() : items.get(next++), second);
                    running.add(attempt);
                    workers.execute(attempt.task);
                }
                if (stopped.getAsBoolean()) break;
                Attempt finished = awaitResult();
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
            workers.shutdownNow();
        }
        return failed;
    }

    // FutureTask 取消时立即投递完成事件，不必等待阻塞中的系统解码器返回。
    private Attempt awaitResult() throws InterruptedException {
        Attempt oldest = running.iterator().next();
        long remaining = oldest.deadline - SystemClock.elapsedRealtime();
        Attempt result = completed.poll(Math.max(0, remaining), TimeUnit.MILLISECONDS);
        if (result == null) {
            oldest.cancel();
            result = completed.take();
        }
        running.remove(result);
        return result;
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
                @Override protected void done() { completed.offer(Attempt.this); }
            };
        }

        void cancel() {
            cancelled = true;
            task.cancel(true);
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
            var bitmap = RemotePreview.decode(g, server, item, edge, read, () -> true, null);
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
