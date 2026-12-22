package io.todu.spicture;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 只在文件头能确定 mdat 结束位置时预取后续 moov，不扫描视频正文。 */
final class VideoIndex {
    private static final int FTYP = 0x66747970, MDAT = 0x6d646174, MOOV = 0x6d6f6f76;
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, 2, 5, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "VideoIndex"));
    private final int capacity;
    private volatile boolean stopped;
    private final ReadCancellation signal = new ReadCancellation(() -> stopped);
    private long start = -1;
    private byte[] bytes;
    private int available;
    private boolean pending;

    VideoIndex(int capacity) {
        this.capacity = capacity;
    }

    // 0 表示还需更多头部数据，-1 表示交给播放器正常解析。支持 64 位扩展长度。
    static long locate(ByteBuffer header, long length) {
        int at = 0;
        while (at + 8 <= header.limit()) {
            int type = header.getInt(at + 4);
            if ((at == 0 && type != FTYP) || type == MOOV) return -1;
            long size = Integer.toUnsignedLong(header.getInt(at));
            if (size == 1) {
                if (at + 16 > header.limit()) return 0;
                size = header.getLong(at + 8);
                if (size < 16) return -1;
            }
            if (size < 8 || size > length - at) return -1;
            long end = at + size;
            if (type == MDAT) return length - end >= 8 ? end : -1;
            if (end > VideoRanges.BLOCK) return -1;
            at = (int) end;
        }
        return 0;
    }

    synchronized void inspect(Server server, String path, long length, VideoRanges ranges) {
        if (stopped || start >= 0) return;
        long offset = ranges.indexOffset();
        if (offset == 0) return;
        if (offset < VideoRanges.BLOCK || length - offset > (64L << 20) || ranges.contains(offset)) {
            stopped = true;
            return;
        }
        int limit = (int) Math.min(capacity, ranges.cachedTail(length) - offset);
        if (limit < 8) {
            stopped = true;
            return;
        }
        start = offset;
        pending = true;
        try {
            WORKERS.execute(() -> load(server, path, length, limit));
        } catch (RejectedExecutionException busy) {
            pending = false;
        }
    }

    private void load(Server server, String path, long length, int limit) {
        try (var source = server.source(path, length, signal)) {
            byte[] block = new byte[limit];
            int used = 0;
            while (!stopped && used < limit) {
                int n = source.readSome(start + used, block, used, limit - used);
                if (n <= 0) break;
                used += n;
                if (available == 0) {
                    if (used < 8) continue;
                    ByteBuffer box = ByteBuffer.wrap(block);
                    if (box.getInt(4) != MOOV) break;
                    long size = Integer.toUnsignedLong(box.getInt(0));
                    if (size == 1) {
                        if (used < 16) continue;
                        size = box.getLong(8);
                        if (size < 16) break;
                    }
                    if (size < 8 || size > length - start) break;
                    limit = (int) Math.min(size, limit);
                }
                synchronized (this) {
                    if (stopped) break;
                    bytes = block;
                    available = Math.min(used, limit);
                    notifyAll();
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 不支持分段或并发打开时，主读取继续按原路径取数。
        } finally {
            synchronized (this) {
                pending = false;
                notifyAll();
            }
        }
    }

    synchronized int copy(long position, byte[] target, int offset, int count) throws InterruptedIOException {
        long delta = position - start;
        if (start < 0 || stopped || delta < 0 || delta >= capacity) return 0;
        if (pending && delta >= available) {
            try {
                wait(40);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
            if (pending && delta >= available) stop();
        }
        if (delta >= available) return 0;
        int n = Math.min(count, available - (int) delta);
        System.arraycopy(bytes, (int) delta, target, offset, n);
        return n;
    }

    synchronized void stop() {
        stopped = true;
        bytes = null;
        available = 0;
        notifyAll();
        signal.abort();
    }
}
