package io.todu.spicture;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.*;

/** 解码当前块时异步读取下一块，每个请求最多持有两个缓冲区，不拼装或保留原图。 */
final class PreviewInput extends InputStream {
    private static final int BLOCK = 64 * 1024;
    private final RemoteSource source;
    private final ExecutorService readers;
    private byte[] current = new byte[BLOCK];
    private byte[] next = new byte[BLOCK];
    private Future<Integer> pending;
    private long offset;
    private int cursor, count;
    private boolean failed;

    boolean failed() { return failed; }

    PreviewInput(RemoteSource source, ExecutorService readers) {
        this.source = source;
        this.readers = readers;
        schedule();
    }

    private void schedule() {
        if (offset >= source.getSize()) {
            pending = null;
            return;
        }
        long position = offset;
        byte[] target = next;
        pending = readers.submit(() -> source.readAt(position, target, 0, target.length));
    }

    private boolean availableBlock() throws IOException {
        if (cursor < count) return true;
        if (pending == null) return false;
        try {
            count = pending.get();
        } catch (InterruptedException stopped) {
            failed = true;
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (ExecutionException | CancellationException failure) {
            failed = true;
            throw new IOException(failure);
        }
        if (count <= 0) {
            failed = true;
            throw new java.io.EOFException();
        }
        byte[] previous = current;
        current = next;
        next = previous;
        offset += count;
        cursor = 0;
        schedule();
        return true;
    }

    @Override public int read() throws IOException {
        return availableBlock() ? current[cursor++] & 255 : -1;
    }

    @Override public int read(byte[] bytes, int start, int length) throws IOException {
        if (length == 0) return 0;
        if (!availableBlock()) return -1;
        int size = Math.min(length, count - cursor);
        System.arraycopy(current, cursor, bytes, start, size);
        cursor += size;
        return size;
    }

    @Override public void close() {
        // 底层连接由外层任务持有，解码提前完成时只撤销未开始的读操作。
        if (pending != null) pending.cancel(false);
    }
}
