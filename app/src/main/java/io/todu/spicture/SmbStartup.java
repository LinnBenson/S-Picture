package io.todu.spicture;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 大视频首播只多开一个只读句柄。主线程不等待网络，加载线程按偏移接收下一块。 */
final class SmbStartup {
    // jcifs 的默认接收区还要扣除协议头，整读 64 KiB 会产生额外的小请求。
    static final int BLOCK = 60 * 1024;
    // 给尚在退出的旧读取留一个位置。两个线程都阻塞时直接走主读取，不积压旧视频。
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, 2, 10, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "SmbVideoStart"));
    private final Server server;
    private final String path;
    private boolean started;
    private final long length;
    private final VideoRanges ranges;
    private final ReadCancellation signal = new ReadCancellation(() -> this.stopped);
    private volatile boolean stopped;
    private byte[] data = new byte[BLOCK];
    private long offset = -1;
    private int count;
    private boolean pending;
    private long waitMillis = 12;
    private int remaining = (8 << 20) / BLOCK;

    SmbStartup(Server server, Media media, VideoRanges ranges) {
        this.server = server;
        path = media.remote;
        length = media.size;
        this.ranges = ranges;
        // 主读取负责首块，辅助句柄同时获取下一块。文件头已缓存时直接接上缺口。
        long next = ranges.afterCached(0);
        if (next <= VideoRanges.BLOCK) request(next == 0 ? BLOCK : next);
    }

    private void run() {
        try (var source = server.source(path, length, signal)) {
            while (true) {
                long position;
                synchronized (this) {
                    while (!pending && !stopped) {
                        wait(5000);
                        if (!pending) return;
                    }
                    if (stopped) return;
                    position = offset;
                }
                long startedAt = System.nanoTime();
                int n = source.readAt(position, data, 0, BLOCK);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
                if (n <= 0) return;
                synchronized (this) {
                    // 慢链路给在途块留出少量时间，避免主读取重复发送同一请求。
                    waitMillis = Math.max(4, Math.min(64, elapsed / 2 + 2));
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
                stopped = true;
                data = null;
                notifyAll();
            }
        }
    }

    private void request(long position) {
        if (pending || stopped || position >= length || ranges.contains(position)
                || (position == offset && count > 0)) return;
        if (remaining <= 0) {
            stop();
            return;
        }
        remaining--;
        offset = position;
        count = 0;
        pending = true;
        if (!started) {
            started = true;
            try {
                WORKERS.execute(this::run);
            } catch (RejectedExecutionException busy) {
                stopped = true;
            }
        }
    }

    // 主读取处理当前块，辅助读取只负责紧随其后的一块。跳转后不等待旧位置。
    synchronized int take(long position, byte[] target) throws InterruptedIOException {
        if (stopped) return 0;
        if (position == offset && pending) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            try {
                long left;
                while (pending && !stopped && (left = deadline - System.nanoTime()) > 0)
                    TimeUnit.NANOSECONDS.timedWait(this, left);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
        if (stopped || pending) return 0;
        if (position == offset && count > 0) {
            System.arraycopy(data, 0, target, 0, count);
            int n = count;
            count = 0;
            // 下一块由主句柄读取，辅助句柄提前再读一块，与解码和主读取重叠。
            if (length - position > n + BLOCK) {
                request(position + n + BLOCK);
                notifyAll();
            }
            return n;
        }
        if (length - position > BLOCK) {
            request(position + BLOCK);
            notifyAll();
        }
        return 0;
    }

    synchronized void stop() {
        if (stopped) return;
        stopped = true;
        notifyAll();
        signal.abort();
    }
}
