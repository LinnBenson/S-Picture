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
    private final SmbReadLane[] lanes;
    private final long bytesPerSecond;
    private volatile boolean stopped;
    private final VideoReadPolicy policy;
    private final boolean fixed;
    private final boolean multiple;
    private boolean yielding;
    // 同一条输入流从邻图变为当前图时，只扩展后续窗口，不重新打开文件头。
    java.util.function.BooleanSupplier primary;
    private boolean warming;
    private int depth = 1;
    private long expected = -1;
    private int consecutive;
    private int sampled, previousDepth;
    private long sampleStart;
    private double previousRate;
    private boolean settled;

    SmbStartup(Server server, Media media, VideoRanges ranges, VideoReadPolicy policy, boolean prime) {
        this(server, media, ranges, policy, prime, policy.smbLimit() - 1, policy.fixed(), false);
    }

    // 单路下载也保留读前、读后的源版本检查。
    SmbStartup(Server server, Media media, int setting, int files) {
        this(server, media, new VideoRanges(1), null, false,
                NetworkConcurrency.smbLanes(setting, files) - 1, setting > 0, files > 1);
    }

    private SmbStartup(Server server, Media media, VideoRanges ranges, VideoReadPolicy policy,
            boolean prime, int helpers, boolean fixed, boolean multiple) {
        this.multiple = multiple;
        this.fixed = fixed;
        lanes = new SmbReadLane[helpers];
        // 整文件读取不会跳转，直接从四路起步，减少普通照片在试探阶段消耗的时间。
        if (policy == null && !fixed) {
            int hint = media.size >= (8L << 20) ? (multiple ? server.batchDownloadHint : server.downloadHint) : 0;
            depth = Math.min(hint > 0 ? Math.max(1, hint - 2) : 3, helpers);
        }
        if (policy != null && !fixed && !prime) depth = Math.min(helpers, policy.smbRestart());
        this.server = server;
        this.policy = policy;
        path = media.remote;
        length = media.size;
        this.ranges = ranges;
        bytesPerSecond = media.duration > 0 ? (long) (length * 1000.0 / media.duration) : 0;
        if (prime && helpers > 0) {
            long gap = ranges.afterCached(0);
            if (gap <= VideoRanges.BLOCK) request(0, gap == 0 ? BLOCK : gap);
        }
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
        if (lanes.length > 3) {
            adjustWindow();
            return;
        }
        long ms = lanes[0].latency();
        long demand = Math.max(bytesPerSecond, 6L << 20);
        long inFlight = ms * Math.min(demand, 128L << 20) / 1000;
        int desired = inFlight >= 2L * BLOCK ? 3 : inFlight >= BLOCK ? 2 : 1;
        if (desired > depth && depth < lanes.length) depth++;
        else if (desired < depth && consecutive % 32 == 0) depth--;
    }

    // 高并发时至少观察两轮连续读取，增益不足时退回上一档。
    private void adjustWindow() {
        if (settled || consecutive - sampled < Math.max(8, (depth + 1) * 2)) return;
        long now = System.nanoTime();
        double rate = (double) (consecutive - sampled) / Math.max(1, now - sampleStart);
        if (policy != null && policy.enough(rate * BLOCK * 1e9)) {
            depth = Math.max(1, depth - 2);
            settled = true;
        } else if (previousRate > 0 && rate < previousRate * 1.05) {
            depth = previousDepth;
            settled = true;
        } else if (depth == lanes.length) {
            settled = true;
        } else {
            previousRate = rate;
            previousDepth = depth;
            depth = Math.min(lanes.length, depth + 2);
        }
        if (policy != null) {
            depth = Math.min(depth, Math.max(1, policy.lanes() - 1));
            if (settled) policy.rememberSmb(depth);
            releaseAbove(depth);
        }
        if (policy == null && settled) {
            if (!server.yieldBandwidth()) {
                if (multiple) server.batchDownloadHint = depth;
                else server.downloadHint = depth;
            }
            releaseAbove(depth);
        }
        sampled = consecutive;
        sampleStart = now;
    }

    int take(long position, byte[] target) throws InterruptedIOException {
        if (stopped || lanes.length == 0) return 0;
        if (policy != null) {
            int allowed = policy.lanes() - 1;
            if (depth > allowed) {
                releaseAbove(allowed);
                depth = Math.max(1, allowed);
                expected = -1;
            }
            if (allowed == 0) return 0;
        }
        if (primary != null) {
            boolean neighbor = !primary.getAsBoolean();
            if (neighbor != warming) {
                warming = neighbor;
                depth = warming ? 1 : Math.min(3, lanes.length);
                expected = -1;
            }
        }
        if (expected == position) consecutive++;
        else {
            consecutive = 0;
            if (lanes.length > 3) {
                sampled = 0;
                previousRate = 0;
                sampleStart = System.nanoTime();
                settled = false;
            }
            // 缓存命中可能略过若干块，仍在新窗口内的预读可以继续使用。
            if (expected >= 0 && (position < expected || position - expected > 4L * BLOCK))
                reset();
        }
        // 固定档直接启用所选通道，跳转后仍使用同一档位。
        if (fixed && !warming) depth = policy == null ? lanes.length : Math.max(0, policy.lanes() - 1);
        // 让速只影响之后的预读，前台结束后重新测量，不把受限速度写入学习记录。
        if (policy == null) {
            boolean busy = server.yieldBandwidth();
            if (busy != yielding) {
                yielding = busy;
                if (busy) releaseAbove(1);
                depth = busy ? 1 : fixed ? lanes.length : Math.min(3, lanes.length);
                consecutive = sampled = 0;
                sampleStart = System.nanoTime();
                previousRate = 0;
                settled = false;
            }
            if (busy) depth = 1;
        }
        expected = position + BLOCK;
        for (int i = 0; i < lanes.length; i++) {
            var lane = lanes[i];
            if (lane == null || !lane.matches(position)) continue;
            int n = lane.take(position, target, policy == null);
            if (n > 0) {
                expected = position + n;
                if (i < depth) request(i, expected + (long) depth * BLOCK);
                return n;
            }
            break;
        }
        if (!fixed && !warming && !yielding) adjust();
        for (int i = 0; i < depth; i++) request(i, position + (i + 1L) * BLOCK);
        return 0;
    }

    private void reset() {
        // 跳播必须丢弃旧偏移的请求，但可沿用已稳定的少量并发，避免重新逐档爬升。
        int restart = !fixed && policy != null ? Math.min(depth, Math.min(3, policy.lanes() - 1)) : 1;
        releaseAbove(0);
        depth = Math.max(1, restart);
    }

    private synchronized void releaseAbove(int from) {
        for (int i = from; i < lanes.length; i++) {
            if (lanes[i] != null) lanes[i].stop();
            lanes[i] = null;
        }
    }

    synchronized void stop() {
        stopped = true;
        releaseAbove(0);
    }
}
