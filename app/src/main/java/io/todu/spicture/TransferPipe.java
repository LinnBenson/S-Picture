package io.todu.spicture;

import java.io.*;
import java.util.concurrent.*;
import java.util.function.IntConsumer;

/** 单个文件只有一个读者和一个写者。写入始终在调用线程上按顺序执行。 */
final class TransferPipe {
    static final int SMB_LIMIT = 8;
    static final int PARALLEL_MIN = 1 << 20;
    private static final Executor READERS = new ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> new Thread(r, "TransferRead"),
            new ThreadPoolExecutor.CallerRunsPolicy());
    private final TransferBytes bytes;
    private final long length;
    private final int unit, capacity;
    private final Runnable abort;
    private int window;

    TransferPipe(TransferBytes bytes, long length, boolean smb, Runnable abort) {
        this.bytes = bytes;
        this.length = length;
        this.abort = abort;
        // 64 KiB 直接写入可能超出 SMB 单次协商长度，留出协议头空间。
        unit = smb ? 60 << 10 : 64 << 10;
        Runtime vm = Runtime.getRuntime();
        long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
        int blocks = length < PARALLEL_MIN || free < (32L << 20) ? 1
                : length < (8L << 20) ? 2
                : length < (256L << 20) || free < (96L << 20) ? 4 : 8;
        capacity = (int) Math.max(1, Math.min(length, blocks * unit));
        window = Math.min(unit, capacity);
    }

    private int fill(InputStream in, byte[] data, int limit) throws IOException {
        int used = 0;
        while (used < limit) {
            bytes.check();
            int n = in.read(data, used, limit - used);
            if (n <= 0) throw new EOFException();
            used += n;
        }
        return used;
    }

    void copy(InputStream in, OutputStream out, IntConsumer progress) throws IOException {
        if (length <= 0) throw new IOException("文件大小已变化");
        byte[] current = new byte[capacity];
        byte[] spare = length >= PARALLEL_MIN ? new byte[capacity] : null;
        long written = 0, next = 0;
        int count = fill(in, current, window);
        while (true) {
            bytes.check();
            long start = System.nanoTime();
            int limit = (int) Math.min(length - written - count, window);
            FutureTask<Integer> pending = null;
            if (limit > 0 && spare != null) {
                byte[] target = spare;
                pending = new FutureTask<>(() -> fill(in, target, limit));
                READERS.execute(pending);
            }
            try {
                bytes.check();
                out.write(current, 0, count);
            } catch (IOException | RuntimeException failure) {
                // 不能让仍在读的任务越过流的关闭边界。
                if (pending != null) {
                    abort.run();
                    try {
                        await(pending);
                    } catch (IOException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
                throw failure;
            }
            written += count;
            if (limit == 0) break;
            if (pending == null) count = fill(in, current, limit);
            else {
                count = await(pending);
                byte[] swap = current;
                current = spare;
                spare = swap;
            }
            long now = System.nanoTime();
            if (now >= next) {
                progress.accept((int) (100d * written / length));
                next = now + 150_000_000L;
            }
            // 快连接合并连续块，慢连接缩小在途数据，限制取消延迟。
            if (now - start < 15_000_000L) window = Math.min(capacity, window + unit);
            else if (now - start > 100_000_000L) window = Math.max(unit, window - unit);
        }
        bytes.check();
        if (in.read() != -1) throw new IOException("文件大小已变化");
        bytes.check();
    }

    private int await(FutureTask<Integer> task) throws IOException {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    int count = task.get();
                    if (interrupted) throw new InterruptedIOException();
                    return count;
                } catch (InterruptedException stop) {
                    interrupted = true;
                    abort.run();
                } catch (ExecutionException failure) {
                    if (failure.getCause() instanceof IOException error) throw error;
                    throw new IOException(failure.getCause());
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
