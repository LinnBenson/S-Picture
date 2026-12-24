package io.todu.spicture;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** 只并发读写独立文件。整组收尾后才归还目标会话和判断是否可以提示移除原件。 */
final class TransferBatch {
    static final int MAX_FILES = 4;
    private static final Executor WORKERS = new ThreadPoolExecutor(0, MAX_FILES - 1, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> new Thread(r, "AlbumCopy"));

    interface Progress {
        void update(int sum, int slot, int percent, int[] values);
    }

    interface Copy {
        void run(int index, TransferRead read, TransferBytes bytes) throws Exception;
    }

    private final BooleanSupplier stopped;
    private final TransferRead[] reads;
    private int[] percent;
    private final NetworkConcurrency.Transfer limits;
    private int next;
    private final Progress progress;
    // 加密导入对本机密文做一次回读，传输和校验各占 100。
    private final int full;
    private volatile Exception failure;
    private int completed;

    TransferBatch(int width, NetworkConcurrency.Transfer limits, BooleanSupplier stopped,
            boolean verify, Progress progress) {
        full = verify ? 200 : 100;
        this.stopped = stopped;
        this.progress = progress;
        percent = new int[width];
        this.limits = limits;
        reads = new TransferRead[width];
    }

    static int width(List<Media> items, int first) {
        return width(items, first, false);
    }

    // 单流上传可用第二个文件覆盖往返等待，分块读写的大文件仍独占队列。
    static int width(List<Media> items, int first, boolean singleStreamUpload) {
        // 单流上传不能拆分一个文件。堆空间充足时让常见大小的照片也能占满文件槽。
        long limit = 2L << 20;
        if (singleStreamUpload && first + 2 < items.size()) {
            var vm = Runtime.getRuntime();
            if (vm.maxMemory() - vm.totalMemory() + vm.freeMemory() >= (96L << 20)) limit = 8L << 20;
        }
        long largest = items.get(first).size;
        int count = 1;
        while (count < MAX_FILES && first + count < items.size()) {
            Media item = items.get(first + count);
            largest = Math.max(largest, item.size);
            if (item.size <= 0 || items.get(first).size <= 0) break;
            if (largest >= (32L << 20) && !singleStreamUpload) break;
            if (count >= 2 && largest >= limit) break;
            for (int i = 0; i < count; i++)
                if (item.name.equalsIgnoreCase(items.get(first + i).name)) return count;
            count++;
        }
        return count;
    }

    // 在同一大小档位内滚动补位。遇到重名、未知长度或大文件时先收尾。
    static int queueSize(List<Media> items, int first, int width) {
        if (width < 2) return width;
        long limit = width > 2 ? 2L << 20 : 32L << 20;
        for (int i = 0; i < width; i++) {
            long size = items.get(first + i).size;
            if (size >= (32L << 20)) return width;
            if (width > 2 && size >= limit) limit = 8L << 20;
        }
        int count = width;
        while (count < width * 4 && first + count < items.size()) {
            Media next = items.get(first + count);
            if (next.size <= 0 || next.size >= limit) break;
            for (int i = first; i < first + count; i++) {
                if (next.name.equalsIgnoreCase(items.get(i).name)) return count;
            }
            count++;
        }
        return count;
    }

    TransferBatch queued(int count) {
        if (count != reads.length) percent = new int[count];
        return this;
    }

    synchronized void abort() {
        for (var read : reads) if (read != null) read.abort();
    }

    private boolean cancelled() {
        return failure != null || stopped.getAsBoolean();
    }

    synchronized int completed() {
        return completed;
    }

    private synchronized void report(int slot, int value) {
        percent[slot] = value;
        int sum = 0;
        for (int current : percent) sum += current;
        // 总进度累加所有文件，文件名及百分比跟随当前最靠前的未完成项。
        int visible = 0;
        while (visible + 1 < percent.length && percent[visible] == full) visible++;
        progress.update(sum, visible, percent[visible], percent);
    }

    void run(List<Media> items, int first, Copy copy) throws Exception {
        var tasks = new ArrayList<CompletableFuture<Void>>();
        try {
            for (int i = 1; i < reads.length; i++) {
                int slot = i;
                try {
                    tasks.add(CompletableFuture.runAsync(() -> drain(items, first, slot, copy), WORKERS));
                } catch (RejectedExecutionException busy) {
                    // 并发池已满时由已启动的槽和当前线程继续消费，不额外创建工作线程。
                    break;
                }
            }
            drain(items, first, 0, copy);
        } finally {
            // 不使用 cancel(true) 提前结束等待，避免清理临时文件时目标连接已被释放。
            if (!tasks.isEmpty()) CompletableFuture.allOf(tasks.toArray(new CompletableFuture<?>[0])).join();
        }
        if (failure != null) throw failure;
        if (cancelled() || completed() != percent.length) throw new InterruptedIOException();
    }

    private void drain(List<Media> items, int first, int worker, Copy copy) {
        while (!cancelled()) {
            int slot;
            TransferRead read;
            synchronized (this) {
                if (next >= percent.length || failure != null) return;
                slot = next++;
                read = new TransferRead(this::cancelled, reads.length, limits, worker);
                reads[worker] = read;
            }
            one(items, first, slot, read, copy);
        }
    }

    private void one(List<Media> items, int first, int slot, TransferRead read, Copy copy) {
        if (cancelled()) return;
        try {
            var bytes = new TransferBytes(items.get(first + slot).size, full == 200, this::cancelled)
                    .report((value, checking) -> report(slot, Math.min((checking ? 100 : 0) + value, full - 1)));
            copy.run(first + slot, read, bytes);
            synchronized (this) {
                completed++;
                report(slot, full);
            }
        } catch (Exception problem) {
            synchronized (this) {
                if (failure != null) return;
                failure = problem;
            }
            abort();
        }
    }
}
