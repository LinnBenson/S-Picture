package io.todu.spicture;

import java.io.InterruptedIOException;

/** 主句柄负责首块和跳转目标，辅助句柄按偏移交错读取，不等待无关区段。 */
final class SmbStartup {
    // jcifs 默认接收区需要扣除协议头，避免每次整读 64 KiB 产生额外的小请求。
    static final int BLOCK = 60 * 1024;
    private final Server server;
    private final String path;
    private final long length;
    private final VideoRanges ranges;
    private final SmbReadLane[] lanes = new SmbReadLane[3];
    private final long bytesPerSecond;
    private volatile boolean stopped, sustained;
    private int remaining = (8 << 20) / BLOCK;
    private int depth = 1;
    private long expected = -1;
    private int consecutive;

    SmbStartup(Server server, Media media, VideoRanges ranges, boolean sustained, boolean prime) {
        this.server = server;
        this.sustained = sustained;
        path = media.remote;
        length = media.size;
        this.ranges = ranges;
        bytesPerSecond = media.duration > 0 ? (long) (length * 1000.0 / media.duration) : 0;
        if (prime) {
            long gap = ranges.afterCached(0);
            if (gap <= VideoRanges.BLOCK) request(0, gap == 0 ? BLOCK : gap);
        }
    }

    void sustain() {
        sustained = true;
    }

    private synchronized void request(int lane, long offset) {
        if (stopped || offset >= length || ranges.contains(offset)) return;
        for (var other : lanes) if (other != null && other.matches(offset)) return;
        if (lanes[lane] == null) lanes[lane] = new SmbReadLane(server, path, length, ranges);
        lanes[lane].request(offset);
    }

    // 以单块往返耗时估算单通道吞吐，连续读取稳定后再增加句柄。
    private void adjust() {
        if (lanes[0] == null || consecutive < 4) return;
        long ms = lanes[0].latency();
        long demand = Math.max(bytesPerSecond, sustained ? 6L << 20 : 2L << 20);
        long inFlight = ms * Math.min(demand, 128L << 20) / 1000;
        int desired = inFlight >= 2L * BLOCK ? 3 : inFlight >= BLOCK ? 2 : 1;
        if (desired > depth) depth++;
        else if (desired < depth && consecutive % 32 == 0) depth--;
    }

    int take(long position, byte[] target) throws InterruptedIOException {
        if (stopped) return 0;
        if (!sustained && --remaining < 0) {
            stop();
            return 0;
        }
        if (expected == position) consecutive++;
        else {
            consecutive = 0;
            // 缓存命中可能略过若干块，仍在新窗口内的预读可以继续使用。
            if (expected >= 0 && (position < expected || position - expected > 4L * BLOCK))
                reset();
        }
        expected = position + BLOCK;
        for (int i = 0; i < lanes.length; i++) {
            var lane = lanes[i];
            if (lane == null || !lane.matches(position)) continue;
            int n = lane.take(position, target);
            if (n > 0) {
                expected = position + n;
                if (i < depth) request(i, expected + (long) depth * BLOCK);
                return n;
            }
            break;
        }
        adjust();
        for (int i = 0; i < depth; i++) request(i, position + (i + 1L) * BLOCK);
        return 0;
    }

    private synchronized void reset() {
        for (int i = 0; i < lanes.length; i++) {
            if (lanes[i] != null) lanes[i].stop();
            lanes[i] = null;
        }
        depth = 1;
    }

    synchronized void stop() {
        stopped = true;
        for (var lane : lanes) if (lane != null) lane.stop();
    }
}
