package io.todu.spicture;

import android.media.MediaDataSource;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.Session;

import java.io.*;
import java.util.function.BooleanSupplier;

import jcifs.smb.SmbFile;
import jcifs.smb.SmbRandomAccessFile;

/** 每个解码器独占文件位置。顺序读取复用连接，跳转时直接从目标偏移读取。 */
final class RemoteSource extends MediaDataSource {
    private final Server server;
    private final Session session;
    private final String path;
    private final long length;
    private final BooleanSupplier cancelled;
    private final byte[] buffer = new byte[VideoRanges.BLOCK];
    private VideoRanges ranges;
    private Media observed;

    RemoteSource observe(Media media) {
        if (session != null) observed = media;
        return this;
    }
    VideoDataSource.Reuse ahead;
    private PreviewBudget budget;
    private boolean videoPreview;
    private boolean preview, handoff, delivered, transferring;
    private SmbStartup transferAhead;

    private int transferRequests;

    private SftpWindow.Sample sample;
    private long readNanos;

    void transfer(SmbStartup parallel, int requests, int width) {
        if (session != null && requests == 0) {
            sample = server.sftpWindow.sample(length, width);
            requests = sample != null ? sample.requests() : length < (1L << 20) ? 8 : 64 / width;
        }
        transferRequests = requests;
        transferring = true;
        transferAhead = parallel;
    }

    RemoteSource videoPreview(PreviewBudget budget) {
        videoPreview = true;
        return limit(budget);
    }

    void keepForPlayback() {
        handoff = true;
    }

    RemoteSource preview() {
        preview = true;
        return this;
    }
    private final byte[] single = new byte[1];

    RemoteSource limit(PreviewBudget budget) {
        this.budget = budget;
        preview = budget != null;
        return this;
    }

    // 视频解析常在文件头、尾部索引和首个关键帧之间跳转，保留最初读到的文件头。
    private byte[] header;
    private long start = -1;
    private int count;
    private SmbFile file;
    private SmbRandomAccessFile random;
    private ChannelSftp channel;
    private InputStream stream;
    private boolean closed, claimed;

    // 初始化播放器时预热同一个读取器。加载线程先到则跳过，绝不在界面线程等连接。
    synchronized void prime() {
        if (closed || claimed || cancelled.getAsBoolean()) return;
        long gap = ranges.afterCached(0);
        if (gap >= length || gap > VideoRanges.BLOCK + ahead.streamBytes) return;
        try {
            // 避免在未确认支持 Range 时请求缓存之后的数据。
            if (gap == 0 || server.dav == null || ranges.davPartial) refill(gap);
        } catch (IOException unavailable) {
            try {
                close();
            } catch (IOException ignored) {
                // 预热失败由正式加载重新建立连接。
            }
        }
    }

    synchronized boolean claim() {
        claimed = true;
        return !closed;
    }

    RemoteSource(Server server, Session session, String path, long length, BooleanSupplier cancelled) {
        this.server = server;
        this.session = session;
        this.path = path;
        this.length = length;
        this.cancelled = cancelled;
    }

    RemoteSource reuse(VideoRanges ranges) {
        this.ranges = ranges;
        return this;
    }

    @Override
    public long getSize() {
        return length;
    }

    @Override
    public int readAt(long position, byte[] dest, int offset, int size) throws IOException {
        return read(position, dest, offset, size, true);
    }

    // Media3 允许短读。先交付已有数据，避免为补齐一次请求等待下一轮网络往返。
    int readSome(long position, byte[] dest, int offset, int size) throws IOException {
        return read(position, dest, offset, size, false);
    }

    private synchronized int read(long position, byte[] dest, int offset, int size, boolean fill)
            throws IOException {
        if (closed || cancelled.getAsBoolean()) throw new InterruptedIOException();
        if (size == 0) return 0;
        if (position >= length) return -1;
        // 一次解码请求可能跨越多个缓存块，SFTP 也可能只返回半个块。
        // 尽量填满本次请求，只有到达文件末尾才返回短读。
        int wanted = (int) Math.min(size, length - position);
        int copied = 0;
        while (copied < wanted && (fill || copied == 0)) {
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            long cursor = position + copied;
            if (header != null && cursor < header.length) {
                int n = Math.min(wanted - copied, header.length - (int) cursor);
                System.arraycopy(header, (int) cursor, dest, offset + copied, n);
                copied += n;
                continue;
            }
            if (cursor < start || cursor >= start + count) {
                if (ranges != null) {
                    int hit = ranges.copy(cursor, dest, offset + copied, wanted - copied);
                    if (hit > 0) {
                        copied += hit;
                        continue;
                    }
                }
                if (ahead != null && ahead.index != null) {
                    int hit = ahead.index.copy(cursor, dest, offset + copied, wanted - copied);
                    if (hit > 0) {
                        copied += hit;
                        continue;
                    }
                }
                // 取帧时解析器常先跳到首个关键帧，再回读其前面的索引。沿用已打开的
                // 响应补齐首个缓存页内的间隙，后续回读直接命中，跨页仍按偏移定位。
                long next = start + count;
                if (videoPreview && stream != null && cursor < VideoRanges.BLOCK
                        && cursor > next && next >= 0 && budget.remaining() > cursor - next) {
                    refill(next);
                    continue;
                }
                refill(cursor);
            }
            int index = (int) (cursor - start);
            int n = Math.min(wanted - copied, count - index);
            System.arraycopy(buffer, index, dest, offset + copied, n);
            copied += n;
        }
        if (!delivered && copied > 0) {
            delivered = true;
            if (cancelled instanceof ReadCancellation signal && signal.startup != null)
                signal.startup.data();
        }
        return copied;
    }

    private void refill(long position) throws IOException {
        try {
            if (ranges == null && start == 0 && header == null && position != count)
                header = java.util.Arrays.copyOf(buffer, count);
            int limit = (int) Math.min(buffer.length, length - position);
            boolean playback = !preview && ranges != null;
            // SMB 的每次读取控制在一次协议响应以内，SFTP 继续使用通道内部流水线。
            if (session == null && server.dav == null) limit = Math.min(limit, SmbStartup.BLOCK);
            if (budget != null) limit = budget.limit(limit);
            var startup = ahead == null || ahead.paused ? transferAhead : ahead.startup;
            int n = startup == null ? 0 : startup.take(position, buffer);
            boolean reused = n > 0;
            if (!reused) {
                long started = preview ? System.nanoTime() : 0;
                if (ahead != null) ahead.reading(Thread.currentThread());
                try {
                    if (ahead != null && stream != null) bridgeGap(position);
                    n = server.dav != null ? web(position, limit) : session == null ? smb(position, limit) : sftp(position, limit);
                    if (cancelled.getAsBoolean()) throw new InterruptedIOException();
                } finally {
                    if (ahead != null) ahead.reading(null);
                }
                if (n <= 0) throw new EOFException();
                if (preview) server.sampleRead(n, started);
            }
            if (position == 0 && observed != null && observed.sftpHeader == null
                    && n >= Math.min(length, SftpFiles.SAMPLE))
                observed.sftpHeader = SftpFiles.sample(buffer, length);
            if (playback && cancelled instanceof ReadCancellation signal && signal.startup != null)
                signal.startup.block(position, n, reused);
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            if ((playback || transferring) && (position >>> 20) != ((position + n) >>> 20)
                    && server.yieldBandwidth()) sample = null;
            if (budget != null) budget.record(n);
            if (ranges != null) {
                if (playback) ranges.lastRead = android.os.SystemClock.uptimeMillis();
                ranges.remember(position, buffer, n);
            }
            if (ahead != null && ahead.index != null && position < VideoRanges.BLOCK)
                ahead.index.inspect(server, path, length, ranges);
            start = position;
            count = n;
        } catch (Exception e) {
            if (!cancelled.getAsBoolean()) server.transferFailed(e);
            throw new IOException(e);
        }
    }

    // 解析器或区段缓存跳过少量数据时，沿用 WebDAV 响应或 SFTP 流，避免一次重新定位。
    private void bridgeGap(long position) throws IOException {
        long gap = position - (start + count);
        if (stream instanceof VideoStream video && video.skipBuffered(gap)) {
            start = position;
            count = 0;
            return;
        }
        if (gap <= 0 || gap > 16 * 1024) return;
        while (gap > 0) {
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            int n = stream.read(buffer, 0, (int) gap);
            if (n <= 0) return;
            gap -= n;
        }
        start = position;
        count = 0;
    }

    private InputStream videoStream(InputStream input) {
        if (ahead == null || length < (8L << 20)) return input;
        return new VideoStream(input, () -> ahead.paused || (ahead.policy != null && ahead.policy.idle())
                || cancelled.getAsBoolean(), ahead.streamBytes);
    }

    // 只中止旧预读使用的 HTTP 请求或 SFTP 子通道，不断开相册会话。
    private void discardStream() throws IOException {
        InputStream old = stream;
        stream = null;
        if (old instanceof VideoStream video && video.detachReader()) {
            if (channel != null) {
                ChannelSftp stale = channel;
                channel = null;
                ReadCancellation.closeAsync(stale::disconnect);
            } else if (cancelled instanceof ReadCancellation signal) {
                signal.abort();
            }
        } else if (old != null) old.close();
    }

    // 连续读取复用响应流，只有跳转时才重新请求。
    private int web(long position, int limit) throws IOException {
        if (stream == null || position != start + count
                || (stream instanceof DavSegment part && part.complete())
                || (stream instanceof VideoStream video && video.complete())) {
            discardStream();
            var signal = cancelled instanceof ReadCancellation read ? read : null;
            var parallel = ahead == null ? null : ahead.dav;
            stream = parallel != null && signal != null ? parallel.open(position, signal)
                    : server.dav.read(path, position, length, signal);
            if (ranges != null && position > 0) ranges.davPartial = stream instanceof DavSegment;
            // 有界分段已并行预取，避免再复制到顺序环形缓冲。
            if (parallel == null || !(stream instanceof DavSegment segment)
                    || segment.remaining() > DavVideo.PART) stream = videoStream(stream);
        }
        return stream.read(buffer, 0, limit);
    }

    private int smb(long position, int limit) throws IOException {
        if (cancelled.getAsBoolean()) throw new InterruptedIOException();
        if (random == null && !preview && ranges != null) {
            var idle = server.videoHandle.take(ranges);
            if (idle != null) {
                file = idle.file();
                random = idle.reader();
                if (cancelled instanceof ReadCancellation signal) signal.opened(random);
                try {
                    if (cancelled.getAsBoolean()) throw new InterruptedIOException();
                    random.seek(position);
                    int n = random.read(buffer, 0, limit);
                    if (n > 0) return n;
                } catch (IOException stale) {
                    if (cancelled.getAsBoolean()) throw stale;
                }
                // 空闲期间连接失效，只重开一次当前文件。
                if (cancelled instanceof ReadCancellation signal) signal.released();
                idle.close();
                random = null;
                file = null;
            }
        }
        if (random == null) {
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            file = server.smbFile(path);
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            random = new SmbRandomAccessFile(file, "r");
            if (cancelled instanceof ReadCancellation signal) signal.opened(random);
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
        }
        random.seek(position);
        return random.read(buffer, 0, limit);
    }

    private int sftp(long position, int limit) throws Exception {
        if (stream != null && position != start + count) discardStream();
        if (channel == null) {
            channel = (ChannelSftp) session.openChannel("sftp");
            // 缩略图限制投机读取，播放时允许更多在途请求覆盖网络往返时间。
            if (preview) channel.setBulkRequests(4);
            else if (transferring) {
                // 独立下载通道在握手前设置流水线深度，不改变浏览、缩略图和播放的通道。
                int count = transferRequests;
                var vm = Runtime.getRuntime();
                if (vm.maxMemory() - vm.totalMemory() + vm.freeMemory() < (24L << 20)) {
                    count = Math.min(count, 8);
                    sample = null;
                }
                channel.setBulkRequests(count);
            } else if (ranges != null) {
                int count = server.playbackRequests();
                // 仅在连接前设置请求队列，避免替换仍有响应在途的 SFTP 队列。
                if (ahead != null && ahead.policy != null && length >= (1L << 20))
                    count = ahead.policy.requests(count);
                channel.setBulkRequests(count);
            }
            if (cancelled instanceof ReadCancellation signal) signal.opened(channel);
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            channel.connect(12000);
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
        }
        if (stream == null) {
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            stream = videoStream(channel.get(SftpFiles.literal(path), null, position));
        }
        if (sample == null) return stream.read(buffer, 0, limit);
        long before = System.nanoTime();
        int n = stream.read(buffer, 0, limit);
        readNanos += System.nanoTime() - before;
        if (n > 0 && position + n == length && !cancelled.getAsBoolean() && !server.yieldBandwidth())
            sample.record(transferRequests, (double) length / Math.max(1, readNanos));
        return n;
    }

    InputStream input() {
        return new InputStream() {
            long cursor;
            @Override
            public int read(byte[] bytes, int offset, int size) throws IOException {
                int n = readAt(cursor, bytes, offset, size);
                if (n > 0) cursor += n;
                return n;
            }

            @Override
            public int read() throws IOException {
                return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
            }
        };
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        if (stream instanceof VideoStream video && video.detachReader()) {
            stream = null;
            if (channel == null && cancelled instanceof ReadCancellation signal) signal.abort();
        }
        if (cancelled instanceof ReadCancellation signal) signal.released();
        if (handoff && random != null && !cancelled.getAsBoolean()
                && server.videoHandle.offer(ranges, new SmbVideoHandle.OpenFile(file, random))) return;
        try {
            if (stream != null && (server.dav != null || !cancelled.getAsBoolean())) stream.close();
            if (random != null) random.close();
        } finally {
            if (channel != null) channel.disconnect();
            if (file != null) file.close();
        }
    }
}
