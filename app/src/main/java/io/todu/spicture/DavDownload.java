package io.todu.spicture;

import java.io.*;
import java.util.concurrent.*;

/** 主响应顺序写入，确认强版本标识和区间后，按消费顺序滚动预读。 */
final class DavDownload extends InputStream {
    private static final Executor WORKERS = new ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> new Thread(r, "DavRange"));
    private final Server server;
    private final WebDav dav;
    private final Media item;
    private final ReadCancellation signal;
    private final java.util.ArrayDeque<Part> parts = new java.util.ArrayDeque<>();
    private final int helpers;
    private final long split;
    private long queued;
    private byte[] currentBlock, spare;
    java.util.function.BooleanSupplier primary;
    private volatile boolean stopped;
    private InputStream response;
    private long position;
    private boolean retried, sampling;
    private long started;

    DavDownload(Server server, Media item, ReadCancellation signal, int setting) {
        this.server = server;
        this.dav = server.dav;
        this.item = item;
        this.signal = signal;
        var vm = Runtime.getRuntime();
        long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
        // 首段流式读取，后续最多四路轮换，每段最多 2 MiB。低内存和多文件传输减少并行。
        int helpers = free >= (96L << 20) ? 3 : free >= (32L << 20) ? 1 : 0;
        // 小图切成四份会让额外请求和握手占去大部分时间，自动档最多拆为两段。
        if (setting == 0 && item.size < (2L << 20)) helpers = Math.min(helpers, 1);
        if (setting > 0) helpers = Math.min(helpers, setting - 1);
        if (item.size < TransferPipe.PARALLEL_MIN) helpers = 0;
        if (setting == 0 && item.size >= (8L << 20) && helpers == 3) {
            helpers = server.davDownload.width() - 1;
            sampling = true;
        }
        this.helpers = helpers;
        split = Math.min(item.size / (helpers + 1), 2L << 20);
    }

    private final class Part {
        final long start;
        final int size;
        final ReadCancellation read = new ReadCancellation(() -> stopped || signal.getAsBoolean());
        final FutureTask<byte[]> task;

        Part(long start, int size, byte[] buffer) {
            this.size = size;
            this.start = start;
            task = new FutureTask<>(() -> fetch(start, size, read, buffer));
        }
    }

    // 只保留一个窗口。线程已满时消费已排队的数据，随后从缺口顺序续传。
    private synchronized void startAhead() {
        int limit = server.yieldBandwidth() || (primary != null && !primary.getAsBoolean())
                ? 1 : helpers + (position > 0 ? 1 : 0);
        while (!stopped && parts.size() < limit && queued < item.size) {
            int size = (int) Math.min(split, item.size - queued);
            Part part = new Part(queued, size, spare);
            spare = null;
            try {
                WORKERS.execute(part.task);
            } catch (RejectedExecutionException busy) {
                sampling = false;
                queued = item.size;
                break;
            }
            parts.addLast(part);
            queued += size;
        }
    }

    private InputStream open() throws IOException {
        if (position == 0 && helpers > 0 && !stopped) {
            InputStream first;
            try {
                first = dav.read(item.remote, 0, item.size, signal, item.remoteTag, split);
            } catch (RemoteActions.Changed changed) {
                throw changed;
            } catch (IOException unsupported) {
                if (signal.getAsBoolean()) throw new InterruptedIOException();
                if (unsupported instanceof WebDav.Failure error
                        && error.status != 400 && error.status != 416 && error.status != 501) throw error;
                sampling = false;
                return dav.read(item.remote, 0, item.size, signal, item.remoteTag);
            }
            // 忽略 Range 返回 200 的服务器直接沿用完整响应，避免重复下载。
            if (first instanceof DavSegment part && part.remaining() == split) {
                queued = split;
                startAhead();
            }
            if (queued == 0) sampling = false;
            return first;
        }
        Part part = stopped ? null : parts.peekFirst();
        if (part != null && position == part.start) {
            try {
                byte[] data = part.task.get();
                if (data != null) {
                    synchronized (this) { parts.removeFirst(); }
                    currentBlock = data;
                    startAhead();
                    return new DavSegment(new ByteArrayInputStream(data, 0, part.size), part.size);
                }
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
        }
        if (signal.getAsBoolean()) throw new InterruptedIOException();
        return dav.read(item.remote, position, item.size, signal, item.remoteTag);
    }

    private byte[] fetch(long start, int size, ReadCancellation helper, byte[] buffer) throws IOException {
        if (helper.getAsBoolean()) throw new InterruptedIOException();
        try (var stream = dav.read(item.remote, start, item.size, helper, item.remoteTag, start + size)) {
            if (!(stream instanceof DavSegment part) || part.remaining() != size) return null;
            byte[] data = buffer == null ? new byte[size] : buffer;
            new DataInputStream(stream).readFully(data, 0, size);
            return data;
        } finally {
            helper.released();
        }
    }

    synchronized void abortAhead() {
        stopped = true;
        for (var part : parts) part.read.abort();
    }

    @Override public int read(byte[] data, int offset, int length) throws IOException {
        try {
            return readRange(data, offset, length);
        } catch (IOException failure) {
            if (!signal.getAsBoolean()) {
                server.transferFailed(failure);
                if (sampling && AddressRoutes.unreachable(failure)) server.davDownload.slow(helpers + 1);
            }
            sampling = false;
            throw failure;
        }
    }

    private int readRange(byte[] data, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (sampling && started == 0) started = System.nanoTime();
        if (position == item.size) {
            if (response != null && response.read() != -1) throw new RemoteActions.Changed();
            return -1;
        }
        while (true) {
            if (signal.getAsBoolean()) throw new InterruptedIOException();
            if (response instanceof DavSegment part && part.complete()) release();
            if (response == null) response = open();
            try {
                int n = response.read(data, offset, (int) Math.min(length, item.size - position));
                if (n <= 0) throw new EOFException();
                long before = position;
                position += n;
                if ((before >>> 20) != (position >>> 20)
                        && (server.yieldBandwidth() || primary != null && !primary.getAsBoolean())) sampling = false;
                if (sampling && !stopped && position == item.size && !signal.getAsBoolean()) {
                    server.davDownload.record(helpers + 1, (double) position / Math.max(1, System.nanoTime() - started));
                    sampling = false;
                }
                return n;
            } catch (IOException failure) {
                if (failure instanceof RemoteActions.Changed || retried || position == 0 || signal.getAsBoolean()) throw failure;
                retried = true;
                abortAhead();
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
            // 已消费的缓冲才可交给下一次请求，尾段可复用较大的数组。
            spare = currentBlock;
            currentBlock = null;
        }
    }

    @Override public void close() throws IOException {
        abortAhead();
        release();
    }
}
