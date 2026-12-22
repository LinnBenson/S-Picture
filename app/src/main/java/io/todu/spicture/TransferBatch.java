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
            new SynchronousQueue<>(), r -> new Thread(r, "AlbumCopy"),
            new ThreadPoolExecutor.CallerRunsPolicy());

    interface Progress {
        void update(int sum, int slot, int percent);
    }

    interface Copy {
        void run(int index, TransferRead read, TransferBytes bytes) throws Exception;
    }

    private final BooleanSupplier stopped;
    private final TransferRead[] reads;
    private final int[] percent;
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
        reads = new TransferRead[width];
        for (int i = 0; i < width; i++) reads[i] = new TransferRead(this::cancelled, width, limits);
    }

    // 相同名称保持原顺序。大文件独占连接，不与其他文件的预读叠加。
    static int width(List<Media> items, int first) {
        long largest = items.get(first).size;
        int count = 1;
        while (count < MAX_FILES && first + count < items.size()) {
            Media item = items.get(first + count);
            largest = Math.max(largest, item.size);
            if (largest >= (32L << 20) || (count >= 2 && largest >= (2L << 20))) break;
            for (int i = 0; i < count; i++)
                if (item.name.equalsIgnoreCase(items.get(first + i).name)) return count;
            count++;
        }
        return count;
    }

    void abort() {
        for (var read : reads) read.abort();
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
        progress.update(sum, visible, percent[visible]);
    }

    void run(List<Media> items, int first, Copy copy) throws Exception {
        var tasks = new ArrayList<CompletableFuture<Void>>();
        try {
            for (int i = 1; i < reads.length; i++) {
                int slot = i;
                tasks.add(CompletableFuture.runAsync(() -> one(items, first, slot, copy), WORKERS));
            }
            one(items, first, 0, copy);
        } finally {
            // 不使用 cancel(true) 提前结束等待，避免清理临时文件时目标连接已被释放。
            if (!tasks.isEmpty()) CompletableFuture.allOf(tasks.toArray(new CompletableFuture<?>[0])).join();
        }
        if (failure != null) throw failure;
        if (cancelled() || completed() != reads.length) throw new InterruptedIOException();
    }

    private void one(List<Media> items, int first, int slot, Copy copy) {
        if (cancelled()) return;
        try {
            var bytes = new TransferBytes(items.get(first + slot).size, full == 200, this::cancelled)
                    .report((value, checking) -> report(slot, Math.min((checking ? 100 : 0) + value, full - 1)));
            copy.run(first + slot, reads[slot], bytes);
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
