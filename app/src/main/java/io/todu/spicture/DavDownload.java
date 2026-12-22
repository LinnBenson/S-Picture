package io.todu.spicture;

import java.io.*;
import java.util.concurrent.*;

/** 主响应顺序写入，只有服务器确认版本和范围后才提前读取文件尾，避免大文件反复建立请求。 */
final class DavDownload extends InputStream {
    private static final Executor WORKERS = new ThreadPoolExecutor(0, 3, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> new Thread(r, "DavTail"));
    private final WebDav dav;
    private final Media item;
    private final ReadCancellation signal;
    private final Part[] parts;
    private final long split;
    private int next, submitted;
    java.util.function.BooleanSupplier primary;
    private volatile boolean stopped;
    private InputStream response;
    private long position;
    private boolean retried;

    DavDownload(WebDav dav, Media item, ReadCancellation signal, int setting) {
        this.dav = dav;
        this.item = item;
        this.signal = signal;
        var vm = Runtime.getRuntime();
        long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
        // 主请求顺序读取，最多三个辅助请求各预取 2 MiB。低内存和多文件传输减少并行。
        int helpers = free >= (96L << 20) ? 3 : free >= (32L << 20) ? 1 : 0;
        if (setting > 0) helpers = Math.min(helpers, setting - 1);
        if (item.size < TransferPipe.PARALLEL_MIN) helpers = 0;
        parts = new Part[helpers];
        int size = (int) Math.min(item.size / (helpers + 1), 2 << 20);
        split = item.size - (long) size * helpers;
        for (int i = 0; i < helpers; i++) parts[i] = new Part(split + (long) i * size, size);
        next = helpers;
    }

    private final class Part {
        final long start;
        final ReadCancellation read = new ReadCancellation(() -> stopped || signal.getAsBoolean());
        final FutureTask<byte[]> task;

        Part(long start, int size) {
            this.start = start;
            task = new FutureTask<>(() -> fetch(start, size, read));
        }
    }

    // 邻图只同时请求下一段。切到前台后立即提交剩余分段。
    private void startAhead() {
        int end = primary == null || primary.getAsBoolean() ? parts.length : next + 1;
        while (!stopped && submitted < end) {
            Part part = parts[submitted++];
            try {
                WORKERS.execute(part.task);
            } catch (RejectedExecutionException busy) {
                part.task.cancel(false);
                submitted = parts.length;
                break;
            }
        }
    }

    private InputStream open() throws IOException {
        if (position == 0 && parts.length > 0) {
            InputStream first;
            try {
                first = dav.read(item.remote, 0, item.size, signal, item.remoteTag, split);
            } catch (RemoteActions.Changed changed) {
                throw changed;
            } catch (IOException unsupported) {
                if (signal.getAsBoolean()) throw new InterruptedIOException();
                if (unsupported instanceof WebDav.Failure error
                        && error.status != 400 && error.status != 416 && error.status != 501) throw error;
                return dav.read(item.remote, 0, item.size, signal, item.remoteTag);
            }
            // 忽略 Range 返回 200 的服务器直接沿用完整响应，避免重复下载。
            if (first instanceof DavSegment part && part.remaining() == split) {
                next = 0;
                startAhead();
            }
            return first;
        }
        if (next < parts.length && position == parts[next].start) {
            var part = parts[next++];
            try {
                byte[] data = part.task.get();
                if (data != null) return new DavSegment(new ByteArrayInputStream(data), data.length);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof RemoteActions.Changed changed) throw changed;
                if (failure.getCause() instanceof WebDav.Failure denied
                        && (denied.status == 401 || denied.status == 403)) throw denied;
                if (!(failure.getCause() instanceof IOException)) throw new IOException(failure.getCause());
            } catch (CancellationException busy) {
                // 工作线程不足时，与服务器限制并发一样从首个未交付位置续传。
            }
            abortAhead();
            next = parts.length;
        }
        if (signal.getAsBoolean()) throw new InterruptedIOException();
        return dav.read(item.remote, position, item.size, signal, item.remoteTag);
    }

    private byte[] fetch(long start, int size, ReadCancellation helper) throws IOException {
        if (helper.getAsBoolean()) throw new InterruptedIOException();
        try (var stream = dav.read(item.remote, start, item.size, helper, item.remoteTag, start + size)) {
            if (!(stream instanceof DavSegment part) || part.remaining() != size) return null;
            byte[] data = new byte[size];
            new DataInputStream(stream).readFully(data);
            return data;
        } finally {
            helper.released();
        }
    }

    void abortAhead() {
        stopped = true;
        for (var part : parts) part.read.abort();
    }

    @Override public int read(byte[] data, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (position == item.size) {
            if (response != null && response.read() != -1) throw new RemoteActions.Changed();
            return -1;
        }
        while (true) {
            if (signal.getAsBoolean()) throw new InterruptedIOException();
            if (response instanceof DavSegment part && part.complete()) release();
            if (next < parts.length && submitted < parts.length) startAhead();
            if (response == null) response = open();
            try {
                int n = response.read(data, offset, (int) Math.min(length, item.size - position));
                if (n <= 0) throw new EOFException();
                position += n;
                return n;
            } catch (IOException failure) {
                if (retried || position == 0 || signal.getAsBoolean()) throw failure;
                retried = true;
                abortAhead();
                next = parts.length;
                release();
            }
        }
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
    }

    private void release() throws IOException {
        if (response == null) return;
        try {
            response.close();
        } finally {
            signal.released();
            response = null;
        }
    }

    @Override public void close() throws IOException {
        abortAhead();
        next = parts.length;
        release();
    }
}
