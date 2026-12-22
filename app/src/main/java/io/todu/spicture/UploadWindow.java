package io.todu.spicture;

import java.io.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.*;

/** 顺序读本机原件，按偏移写入同一临时文件。每个句柄只有一块尚未确认的数据。 */
final class UploadWindow implements Closeable {
    interface Writer extends Closeable {
        void write(long position, byte[] data, int count) throws IOException;
    }

    interface Factory {
        Writer open() throws IOException;
    }

    private static final Executor WORKERS = new ThreadPoolExecutor(0, NetworkConcurrency.SMB_MAX, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> new Thread(r, "SmbUpload"),
            new ThreadPoolExecutor.CallerRunsPolicy());

    private final class Lane {
        final Writer writer;
        final byte[] data = new byte[block];
        int count;

        Lane(Writer writer) {
            this.writer = writer;
        }
    }

    private final Factory factory;
    private final TransferBytes bytes;
    private final int block;
    private final ArrayList<Lane> lanes = new ArrayList<>();
    private final ArrayDeque<Lane> idle = new ArrayDeque<>();
    private final CompletionService<Lane> results = new ExecutorCompletionService<>(WORKERS);
    private int limit, width, pending, samples, previousWidth;
    private long confirmed, sampleStart, sampleBytes, nextReport;
    private double previousRate;
    private volatile boolean failed;

    int peak() {
        return lanes.size();
    }

    UploadWindow(Factory factory, TransferBytes bytes, int block, int limit) {
        this.factory = factory;
        this.bytes = bytes;
        this.block = block;
        this.limit = limit;
    }

    private boolean addLane() throws IOException {
        bytes.check();
        try {
            var lane = new Lane(factory.open());
            lanes.add(lane);
            idle.add(lane);
            return true;
        } catch (IOException unavailable) {
            // 部分共享限制同时打开的句柄数，后续不再反复尝试。
            limit = lanes.size();
            return false;
        }
    }

    // 返回 false 时尚未消费输入，调用方可以安全切回单流写入。
    boolean copy(InputStream input, long length) throws IOException {
        if (limit < 2 || !addLane() || !addLane()) return false;
        width = 2;
        if (bytes.fixedUpload()) {
            int target = (int) Math.min(limit, 1 + (length - 1) / block);
            while (width < target && addLane()) width++;
        }
        sampleStart = System.nanoTime();
        long sent = 0;
        try {
            while (sent < length || pending > 0) {
                bytes.check();
                if (failed) throw new IOException("分块写入失败");
                if (sent < length && pending < width) {
                    int count = (int) Math.min(block, length - sent);
                    submit(input, sent, count);
                    sent += count;
                } else {
                    collect(length);
                }
            }
            bytes.check();
            if (confirmed != length || input.read() != -1) throw new IOException("文件大小已变化");
            bytes.check();
            return true;
        } finally {
            // 所有写任务退出后才能关闭句柄、清理临时文件或发布副本。
            failed = true;
            drain();
        }
    }

    private void submit(InputStream input, long position, int count) throws IOException {
        var lane = idle.removeFirst();
        for (int used = 0; used < count;) {
            bytes.check();
            int n = input.read(lane.data, used, count - used);
            if (n <= 0) throw new EOFException();
            used += n;
        }
        lane.count = count;
        results.submit(() -> {
            try {
                bytes.check();
                if (failed) throw new InterruptedIOException();
                lane.writer.write(position, lane.data, count);
                return lane;
            } catch (IOException | RuntimeException error) {
                failed = true;
                throw error;
            }
        });
        pending++;
    }

    private void collect(long length) throws IOException {
        try {
            var result = results.take();
            pending--;
            var lane = result.get();
            idle.addLast(lane);
            confirmed += lane.count;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (ExecutionException failure) {
            throw new IOException(failure.getCause());
        }
        long now = System.nanoTime();
        if (now >= nextReport) {
            bytes.uploadProgress(confirmed);
            nextReport = now + 150_000_000L;
        }
        // 按完整轮次采样，避免把六路的八个分块算成两轮满载。尾部数据不足时停止扩容。
        if (!bytes.fixedUpload() && (width < limit || previousRate > 0)
                && ++samples >= Math.max(8, width * 2)
                && (previousRate > 0 || length - confirmed >= 8L * block)) adjust(now, length - confirmed);
    }

    // 比较相邻窗口的实际确认速率。增加并发没有收益时退回上一档，避免持续抢占共享。
    private void adjust(long now, long bytesRemaining) throws IOException {
        double rate = (double) (confirmed - sampleBytes) / Math.max(1, now - sampleStart);
        if (previousRate > 0 && rate < previousRate * 1.05) {
            width = previousWidth;
            limit = width;
            previousRate = 0;
        } else if (width == limit || bytesRemaining < (long) Math.max(8, (width + 2) * 2) * block) {
            limit = width;
            previousRate = 0;
        } else {
            previousWidth = width;
            int target = Math.min(limit, width + 2);
            while (width < target && addLane()) width++;
            previousRate = width > previousWidth ? rate : 0;
        }
        samples = 0;
        sampleBytes = confirmed;
        sampleStart = System.nanoTime();
    }

    private void drain() {
        boolean interrupted = false;
        while (pending > 0) {
            try {
                results.take();
                pending--;
            } catch (InterruptedException stop) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    @Override public void close() throws IOException {
        IOException failure = null;
        for (var lane : lanes) {
            try {
                lane.writer.close();
            } catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }
}
