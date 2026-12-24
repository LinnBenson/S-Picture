package io.todu.spicture;

import java.io.*;
import java.util.ArrayDeque;
import java.util.concurrent.*;

/** 主请求直接交给解析器。仅在连续读取且服务器确认版本和区间后预取相邻段。 */
final class DavVideo {
    static final int PART = 256 << 10;
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, 3, 10, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "DavVideo"));
    private final Server server;
    private final WebDav dav;
    private final String path, tag;
    private final long length;
    private final VideoReadPolicy policy;
    private final ArrayDeque<Part> pending = new ArrayDeque<>();
    private volatile int generation;
    private long next = -1, started, first;
    private int width = 1;
    private double previous;
    private boolean settled, disabled;
    // 首段仍走单路，后续跳转最多从已验证的双路起步。
    private int provenWidth = 1;

    DavVideo(Server server, Media item, VideoReadPolicy policy) {
        this.server = server;
        dav = server.dav;
        provenWidth = Math.max(1, server.davHint);
        this.policy = policy;
        path = item.remote;
        tag = item.remoteTag;
        length = item.size;
    }

    private final class Part {
        final long offset;
        final ReadCancellation signal;
        final FutureTask<byte[]> task;

        Part(long offset, int token) {
            this.offset = offset;
            signal = new ReadCancellation(() -> token != generation);
            task = new FutureTask<>(this::load);
        }

        private byte[] load() throws IOException {
            try (var input = dav.read(path, offset, length, signal, tag, offset + PART)) {
                if (!(input instanceof DavSegment segment) || segment.remaining() != PART)
                    throw new IOException();
                byte[] bytes = new byte[PART];
                new DataInputStream(input).readFully(bytes);
                return bytes;
            }
        }
    }

    synchronized void cancelAhead() {
        generation++;
        for (var part : pending) {
            part.task.cancel(true);
            part.signal.abort();
        }
        pending.clear();
    }

    private synchronized void schedule(int token) {
        if (generation != token || policy.idle()) return;
        for (int i = 1; i < width && next + PART <= length; i++) {
            var part = new Part(next, token);
            try {
                WORKERS.execute(part.task);
                pending.addLast(part);
                next += PART;
            } catch (RejectedExecutionException busy) {
                break;
            }
        }
    }

    private InputStream consume(long position) throws IOException {
        Part part;
        synchronized (this) {
            part = pending.peekFirst();
            if (part == null || part.offset != position) return null;
        }
        try {
            return new DavSegment(new ByteArrayInputStream(part.task.get()), PART);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RemoteActions.Changed changed) throw changed;
            disabled = true;
            return null;
        } catch (CancellationException cancelled) {
            return null;
        } finally {
            synchronized (this) {
                pending.remove(part);
            }
        }
    }

    // 用完整一组的交付时间比较吞吐，避免把内存命中当作网络提速。
    private void adjust(long position) {
        long now = System.nanoTime();
        if (policy.fixed()) {
            width = policy.lanes();
            return;
        }
        if (position != next || started == 0) {
            width = policy.idle() || started == 0 ? 1 : Math.min(2, provenWidth);
            previous = 0;
            settled = false;
        } else if (!settled) {
            double rate = (position - first) * 1e9 / Math.max(1, now - started);
            if (policy.idle()) {
                previous = 0;
                width = 1;
            } else if (width == 1 && policy.singleStream(rate)) {
                provenWidth = 1;
                settled = true;
            } else if (previous > 0 && rate < previous * 1.05) {
                width = Math.max(1, width / 2);
                provenWidth = width;
                settled = true;
            } else {
                if (previous > 0) provenWidth = width;
                if (width >= 4 || policy.enough(rate)) settled = true;
                else {
                    previous = rate;
                    width *= 2;
                }
            }
        }
        if (settled && !policy.idle()) server.davHint = provenWidth;
        int allowed = policy.lanes();
        // 水位限制了实际请求数时，不把同档位的两次读取当作扩容前后样本。
        if (width > allowed) {
            width = allowed;
            previous = 0;
            settled = false;
        }
        first = position;
        started = now;
    }

    InputStream open(long position, ReadCancellation main) throws IOException {
        InputStream ready = consume(position);
        if (ready != null) return ready;
        cancelAhead();
        int token = generation;
        if (main.getAsBoolean()) throw new InterruptedIOException();
        adjust(position);
        if (disabled || (!policy.fixed() && policy.idle()) || length - position <= PART
                || (settled && width == 1))
            return dav.read(path, position, length, main, tag);
        next = position + PART;
        InputStream input;
        try {
            input = dav.read(path, position, length, main, tag, next);
        } catch (RemoteActions.Changed changed) {
            throw changed;
        } catch (IOException unsupported) {
            if (main.getAsBoolean()) throw unsupported;
            disabled = true;
            return dav.read(path, position, length, main, tag);
        }
        if (input instanceof DavSegment segment && segment.remaining() == PART) schedule(token);
        else disabled = true;
        return input;
    }
}
