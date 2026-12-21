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
        private volatile RemoteSource warming;
        volatile SmbStartup startup;

        void prime(RemoteSource input, java.util.concurrent.Executor executor) {
            input.ahead = this;
            idle = warming = input;
            try {
                executor.execute(() -> {
                    try {
                        input.prime();
                    } finally {
                        warming = null;
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                warming = null;
            }
        }

        void endStartup() {
            var current = startup;
            startup = null;
            if (current != null) current.stop();
        }

        private boolean released;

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
            endStartup();
            released = true;
            RemoteSource input = take();
            // 只有正在读取的文件需要中断，空闲文件直接关闭一次。
            if (input == null || input == warming) read.abort();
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
        source = reuse == null ? null : reuse.take();
        if (source != null && !source.claim()) source = null;
        if (source == null) source = server.source(path, size, cancelled).reuse(ranges).limit(budget);
        if (reuse != null) source.ahead = reuse;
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
            n = source.readSome(position, buffer, offset, (int) Math.min(length, remaining));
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
        if (source == null) return;
        try {
            if (failed || reuse == null || cancelled.getAsBoolean() || !reuse.offer(source))
                source.close();
        } finally {
            source = null;
            uri = null;
            transferEnded();
        }
    }
}
