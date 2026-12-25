package io.todu.spicture;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** WebDAV 和 SFTP 在原响应上顺序预读，只有一个线程可以操作底层流。 */
final class VideoStream extends InputStream {
    private static final int STEP = 64 << 10;
    private static final ThreadPoolExecutor READERS = new ThreadPoolExecutor(
            0, 3, 10, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "VideoStream"));
    private final InputStream input;
    private final BooleanSupplier paused;
    private final int capacity;
    private byte[] ring;
    private int head, buffered, window = STEP;
    private long delivered, remaining;
    private boolean filling, closed, eof;
    private IOException failure;

    VideoStream(InputStream input, BooleanSupplier paused, int capacity) {
        this.input = input;
        this.paused = paused;
        this.capacity = capacity;
        // 后台可能已经读到分段末尾，按前台实际消费的位置判断是否需要续传。
        remaining = input instanceof DavSegment segment ? segment.remaining() : -1;
    }

    synchronized boolean complete() {
        return remaining == 0;
    }

    synchronized boolean skipBuffered(long gap) {
        if (gap <= 0 || gap > buffered || closed) return false;
        head = (head + (int) gap) % capacity;
        buffered -= (int) gap;
        delivered += gap;
        if (remaining >= 0) remaining -= gap;
        return true;
    }

    private void schedule() {
        // 探测封装和短距离跳转直接沿用同步读取，避免只需要文件头时提前拉取正文。
        if (delivered < 2L * STEP || filling || closed || eof || failure != null
                || paused.getAsBoolean() || buffered > window / 2 || complete()) return;
        if (ring == null) ring = new byte[capacity];
        filling = true;
        try {
            READERS.execute(this::fill);
        } catch (RejectedExecutionException busy) {
            filling = false;
        }
    }

    private void fill() {
        try {
            while (true) {
                int tail, size;
                synchronized (this) {
                    if (closed || buffered >= window || paused.getAsBoolean()) return;
                    tail = (head + buffered) % capacity;
                    size = Math.min(STEP, Math.min(window - buffered, capacity - tail));
                }
                long start = System.nanoTime();
                int n = input.read(ring, tail, size);
                synchronized (this) {
                    if (n <= 0) {
                        eof = true;
                        return;
                    }
                    // 按实际吞吐和消费者等待情况调节，慢连接只保留少量在途数据。
                    long elapsed = (System.nanoTime() - start) * STEP / n;
                    if (elapsed > 100_000_000L) window = Math.max(STEP, window / 2);
                    else if (buffered == 0 && elapsed < 20_000_000L)
                        window = Math.min(capacity, window + STEP);
                    buffered += n;
                    notifyAll();
                    if (input instanceof DavSegment segment && segment.complete()) return;
                }
            }
        } catch (IOException | RuntimeException error) {
            synchronized (this) {
                failure = new IOException(error);
            }
        } finally {
            boolean detached;
            synchronized (this) {
                detached = closed;
                filling = false;
                notifyAll();
                if (closed) ring = null;
            }
            // 旧流不再复用，由唯一的读取线程收尾，避免与正在进行的 read 并发关闭。
            if (detached) {
                try {
                    input.close();
                } catch (IOException | RuntimeException ignored) {
                    // 跳播时底层请求或通道已经取消。
                }
            }
        }
    }

    @Override public synchronized int read(byte[] dest, int offset, int length) throws IOException {
        if (length == 0) return 0;
        while (!closed && filling && buffered == 0) await();
        if (closed) throw new InterruptedIOException();
        int n;
        if (buffered > 0) {
            n = Math.min(length, Math.min(buffered, capacity - head));
            System.arraycopy(ring, head, dest, offset, n);
            head = (head + n) % capacity;
            buffered -= n;
        } else {
            if (failure != null) throw failure;
            if (eof) return -1;
            n = input.read(dest, offset, length);
            if (n <= 0) return n;
        }
        delivered += n;
        if (remaining >= 0) remaining -= n;
        schedule();
        return n;
    }

    @Override public int read() throws IOException {
        byte[] single = new byte[1];
        return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
    }

    private void await() throws InterruptedIOException {
        try {
            wait();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    // 交出旧流的所有权后，调用方必须取消对应的独占请求，不能再复用通道。
    synchronized boolean detachReader() {
        if (!filling || closed) return false;
        closed = true;
        notifyAll();
        return true;
    }

    @Override public synchronized void close() throws IOException {
        if (closed || detachReader()) return;
        closed = true;
        ring = null;
        input.close();
    }
}
