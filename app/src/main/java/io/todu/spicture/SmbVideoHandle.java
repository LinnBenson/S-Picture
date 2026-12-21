package io.todu.spicture;

import java.io.IOException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import jcifs.smb.SmbFile;
import jcifs.smb.SmbRandomAccessFile;

/** 每个服务器只短暂保留最近一次成功取帧的只读文件，播放接管后不再共享。 */
final class SmbVideoHandle {
    private static final ScheduledThreadPoolExecutor EXPIRY =
            new ScheduledThreadPoolExecutor(1, task -> new Thread(task, "VideoHandle"));
    static {
        EXPIRY.setRemoveOnCancelPolicy(true);
        EXPIRY.setKeepAliveTime(10, TimeUnit.SECONDS);
        EXPIRY.allowCoreThreadTimeOut(true);
    }

    record OpenFile(SmbFile file, SmbRandomAccessFile reader) {
        void close() {
            try {
                reader.close();
            } catch (IOException ignored) {
                // 服务器可能已经断开连接。
            } finally {
                file.close();
            }
        }
    }

    private OpenFile idle;
    private VideoRanges owner;
    private ScheduledFuture<?> expiry;
    private boolean closed;

    synchronized OpenFile take(VideoRanges ranges) {
        if (idle == null || ranges != owner) return null;
        OpenFile result = idle;
        expiry.cancel(false);
        idle = null;
        owner = null;
        return result;
    }

    synchronized boolean offer(VideoRanges ranges, OpenFile value) {
        if (closed) return false;
        if (idle != null) {
            OpenFile old = take(owner);
            EXPIRY.execute(old::close);
        }
        idle = value;
        owner = ranges;
        expiry = EXPIRY.schedule(() -> expire(value), 3, TimeUnit.SECONDS);
        return true;
    }

    private void expire(OpenFile value) {
        synchronized (this) {
            if (idle != value) return;
            idle = null;
            owner = null;
        }
        value.close();
    }

    void close() {
        OpenFile remaining;
        synchronized (this) {
            closed = true;
            remaining = take(owner);
        }
        if (remaining != null) remaining.close();
    }
}
