package io.todu.spicture;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 每条辅助通道只持有一个 SMB 文件句柄和一个数据块。 */
final class SmbReadLane {
    private static final int BLOCK = SmbStartup.BLOCK;
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, NetworkConcurrency.SMB_MAX - 1, 10, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "SmbVideoRead"));
    private final Server server;
    private final String path;
    private boolean started;
    private final long length;
    private final VideoRanges ranges;
    private final ReadCancellation signal = new ReadCancellation(() -> this.stopped);
    private volatile boolean stopped;
    private byte[] data;
    private long offset = -1;
    private int count;
    private boolean pending;
    private long latency;
    private int misses;

    SmbReadLane(Server server, String path, long length, VideoRanges ranges) {
        this.server = server;
        this.path = path;
        this.length = length;
        this.ranges = ranges;
    }

    synchronized boolean matches(long position) {
        return !stopped && offset == position && (pending || count > 0);
    }

    synchronized long latency() {
        return latency;
    }

    private void run() {
        boolean idle = false;
        try (var source = server.source(path, length, signal)) {
            while (true) {
                long position;
                synchronized (this) {
                    while (!pending && !stopped) {
                        wait(5000);
                        if (!pending) {
                            idle = true;
                            return;
                        }
                    }
                    if (stopped) return;
                    position = offset;
                }
                long startedAt = System.nanoTime();
                int n = source.readAt(position, data, 0, BLOCK);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
                if (n <= 0) return;
                synchronized (this) {
                    // 平滑文件打开和偶发延迟对并行度的影响。
                    latency = latency == 0 ? elapsed : (latency * 3 + elapsed) / 4;
                    count = n;
                    pending = false;
                    notifyAll();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException unavailable) {
            // 部分共享限制同一文件的并发打开，主读取路径仍可独立播放。
        } finally {
            synchronized (this) {
                // 空闲退出只归还句柄。关闭期间若收到新请求，交给下一次读取重新派发。
                started = false;
                pending = false;
                count = 0;
                data = null;
                if (!idle) stopped = true;
                notifyAll();
            }
        }
    }

    synchronized void request(long position) {
        if (pending || stopped || position >= length || ranges.contains(position)
                || (position == offset && count > 0)) return;
        if (++misses > 8) {
            stop();
            return;
        }
        offset = position;
        count = 0;
        pending = true;
        notifyAll();
        if (!started) {
            if (data == null) data = new byte[BLOCK];
            started = true;
            try {
                WORKERS.execute(this::run);
            } catch (RejectedExecutionException busy) {
                data = null;
                pending = false;
                stopped = true;
            }
        }
    }

    // 主读取处理当前块，辅助读取只负责紧随其后的一块。跳转后不等待旧位置。
    synchronized int take(long position, byte[] target, boolean sequential) throws InterruptedIOException {
        if (stopped) return 0;
        if (position != offset) return 0;
        if (pending) {
            // 整文件传输需要每一块。给首次打开句柄和高延迟响应留出时间，避免主通道重复读取。
            long waitMs = sequential ? latency == 0 ? 750 : Math.max(100, Math.min(1500, latency * 3))
                    : Math.max(16, Math.min(100, latency * 2 + 4));
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
            try {
                long left;
                while (pending && !stopped && (left = deadline - System.nanoTime()) > 0)
                    TimeUnit.NANOSECONDS.timedWait(this, left);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
        if (stopped || pending || count <= 0) return 0;
        System.arraycopy(data, 0, target, 0, count);
        misses = 0;
        int n = count;
        count = 0;
        return n;
    }

    synchronized void stop() {
        if (stopped) return;
        stopped = true;
        notifyAll();
        signal.abort();
    }
}
