package io.todu.spicture;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSpec;

import java.io.EOFException;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Media3 在加载线程顺序读块。跳转时按新偏移打开，不下载跳过的内容。 */
final class VideoDataSource extends BaseDataSource {
    private final Server server;
    private final String path;
    private final long size;
    private final BooleanSupplier cancelled;
    private final VideoRanges ranges;
    private final PreviewBudget budget;
    private RemoteSource source;
    private Reuse reuse;
    private boolean failed;

    // 每个播放器独享一个空闲句柄，解析器从尾部索引跳回文件头时无需重新打开文件。
    static final class Reuse {
        private RemoteSource idle;
        volatile SmbStartup startup;
        volatile boolean paused;
        VideoReadPolicy policy;
        volatile DavVideo dav;

        void quiet() {
            endStartup();
            var current = dav;
            if (current != null) current.cancelAhead();
        }
        VideoIndex index;
        int streamBytes = 128 << 10;

        void prime(RemoteSource input, java.util.concurrent.Executor executor) {
            input.ahead = this;
            idle = input;
            try {
                executor.execute(input::prime);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                // 加载线程接管未预热的句柄。
            }
        }

        void endStartup() {
            var current = startup;
            startup = null;
            if (current != null) current.stop();
        }

        private boolean released;
        private Thread reader;

        synchronized void reading(Thread thread) {
            reader = thread;
        }

        // 只有加载器已中断旧任务时才关闭对应请求。缓冲内跳转可继续使用原连接。
        synchronized boolean checkInterrupted(ReadCancellation signal) {
            if (released || reader == null) return false;
            if (!reader.isInterrupted()) return true;
            signal.abort();
            return false;
        }

        synchronized RemoteSource take() {
            RemoteSource result = idle;
            idle = null;
            return result;
        }

        synchronized boolean offer(RemoteSource input) {
            if (released || idle != null) return false;
            idle = input;
            return true;
        }

        synchronized void release(ReadCancellation read) {
            paused = true;
            quiet();
            released = true;
            RemoteSource input = take();
            if (index != null) index.stop();
            // 解析器归还主句柄后，顺序预读仍可能在等待网络。
            read.abort();
            if (input != null) ReadCancellation.closeIdle(input);
        }
    }

    VideoDataSource reuse(Reuse handles) {
        reuse = handles;
        return this;
    }

    private Uri uri;
    private long position, remaining;

    static Uri uri(String name) {
        return new Uri.Builder().scheme("spicture").authority("video").appendPath(name).build();
    }

    VideoDataSource(Server server, String path, long size, BooleanSupplier cancelled,
            VideoRanges ranges, PreviewBudget budget) {
        super(true);
        this.server = server;
        this.path = path;
        this.size = size;
        this.cancelled = cancelled;
        this.ranges = ranges;
        this.budget = budget;
    }

    @Override
    public long open(DataSpec spec) throws IOException {
        transferInitializing(spec);
        if (spec.position > size) throw new EOFException();
        position = spec.position;
        remaining = size - position;
        if (spec.length != C.LENGTH_UNSET) remaining = Math.min(remaining, spec.length);
        failed = false;
        uri = spec.uri;
        transferStarted(spec);
        return remaining;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (remaining == 0) return C.RESULT_END_OF_INPUT;
        int n;
        try {
            if (cancelled.getAsBoolean()) throw new java.io.InterruptedIOException();
            int wanted = (int) Math.min(length, remaining);
            // 预热线程可能仍在等网络响应，先交付取帧时缓存的文件头和索引，缺页才接管句柄。
            n = source == null && reuse != null ? ranges.copy(position, buffer, offset, wanted) : 0;
            if (n == 0) {
                if (source == null) {
                    source = reuse == null ? null : reuse.take();
                    if (source != null && !source.claim()) source = null;
                    if (source == null) source = server.source(path, size, cancelled).reuse(ranges).limit(budget);
                    if (reuse != null) source.ahead = reuse;
                }
                n = source.readSome(position, buffer, offset, wanted);
            }
            if (n <= 0) throw new EOFException();
        } catch (IOException error) {
            failed = true;
            throw error;
        }
        position += n;
        remaining -= n;
        bytesTransferred(n);
        return n;
    }

    @Override
    public Uri getUri() { return uri; }

    @Override
    public void close() throws IOException {
        if (uri == null) return;
        try {
            if (source != null && (failed || reuse == null || cancelled.getAsBoolean() || !reuse.offer(source)))
                source.close();
        } finally {
            source = null;
            uri = null;
            transferEnded();
        }
    }
}
