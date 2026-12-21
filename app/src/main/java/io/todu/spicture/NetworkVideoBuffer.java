package io.todu.spicture;

import androidx.media3.common.C;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

/** 只管理当前网络播放器的分配器，预读时长仍由 Media3 按用户设置控制。 */
final class NetworkVideoBuffer extends DefaultLoadControl {
    private final DefaultAllocator pool;
    private final long size;
    private volatile VideoBufferPolicy policy;
    private boolean background;
    private long duration;
    private final int window;
    private long nextUpdate;

    NetworkVideoBuffer(long size, long duration, int low, int high) {
        this(new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE), size, duration, low, high,
                VideoBufferPolicy.current(size, duration, 0));
    }

    private NetworkVideoBuffer(DefaultAllocator pool, long size, long duration, int low, int high,
            VideoBufferPolicy initial) {
        // Media3 只在创建播放器时读取回退时长。后续修正前向预算，不重建解码器。
        super(pool, low, low, high, high, 200, 200, 2000, 2000,
                VideoBufferPolicy.ceiling(Runtime.getRuntime().maxMemory()),
                false, false, initial.backMs(), initial.backMs() == 10000);
        this.pool = pool;
        this.size = size;
        this.duration = duration;
        policy = initial;
        window = size < (8L << 20) ? 0 : initial.bytes() >= (32 << 20) ? 512 << 10 : 128 << 10;
    }

    int windowBytes() {
        return window;
    }

    private int target() {
        // 索引占两份，顺序读或 SMB 辅助通道占一份，计入播放器总预算。
        return policy.bytes() - 3 * window;
    }

    boolean highRate() {
        return policy.highRate();
    }

    synchronized void duration(long value) {
        if (value <= 0 || value == duration) return;
        duration = value;
        refresh();
    }

    synchronized void visibility(boolean hidden) {
        background = hidden;
        refresh();
    }

    synchronized void trim() {
        pool.setTargetBufferSize(0);
        pool.trim();
        refresh();
    }

    private void refresh() {
        // 把本播放器已占用的部分加回预算，避免预读越多、下一次估算的可用空间越少。
        long reserved = (long) pool.getTotalBytesAllocated() + pool.getUnusedBytesAllocated();
        policy = VideoBufferPolicy.current(size, duration, reserved);
        pool.setTargetBufferSize(background ? 0 : target());
        nextUpdate = android.os.SystemClock.elapsedRealtime() + 5000;
    }

    @Override public synchronized boolean shouldContinueLoading(Parameters p) {
        if (android.os.SystemClock.elapsedRealtime() >= nextUpdate) refresh();
        if (background && !p.playWhenReady && p.bufferedDurationUs >= 500000) return false;
        // 回退帧也占用分配器。即使已达预算，也给正在解码的轨道留出继续读取的机会。
        if (p.bufferedDurationUs >= 500000 && pool.getTotalBytesAllocated() >= target()) return false;
        return super.shouldContinueLoading(p);
    }

    @Override public boolean shouldStartPlayback(Parameters p) {
        if (!p.rebuffering) return super.shouldStartPlayback(p);
        long buffered = (long) (p.bufferedDurationUs / Math.max(.01f, p.playbackSpeed));
        return buffered >= policy.resumeMs() * 1000L
                || (buffered >= 500000 && pool.getTotalBytesAllocated() >= target())
                || super.shouldStartPlayback(p);
    }
}
