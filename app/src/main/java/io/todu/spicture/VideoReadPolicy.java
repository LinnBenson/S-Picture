package io.todu.spicture;

/** 播放线程发布缓冲水位，网络线程只读取快照，不跨线程访问播放器。 */
final class VideoReadPolicy {
    private volatile boolean urgent = true, full, constrained;
    private volatile long demand;
    private volatile boolean paused;
    // 同一个播放器跳转后会换掉 SMB 预读器，只保留上轮稳定有效的并发提示。
    private volatile int smbHint = 1;

    void rememberSmb(int depth) {
        if (!idle()) smbHint = Math.max(1, Math.min(3, depth));
    }

    int smbRestart() {
        return Math.max(1, Math.min(smbHint, lanes() - 1));
    }
    private final int fixed;

    VideoReadPolicy(int fixed) {
        this.fixed = fixed;
    }

    boolean fixed() {
        return fixed > 0;
    }

    int smbLimit() {
        return fixed() ? fixed : NetworkConcurrency.smbLanes(0, 1);
    }

    void update(long bufferedUs, long rate, int budget, int highMs, float speed) {
        demand = (long) (rate * Math.max(1f, speed));
        constrained = budget < (24 << 20);
        long target = highMs * 1000L;
        if (demand > 0) target = Math.min(target, budget * 800000L / demand);
        // 两档水位之间保留原状态，避免在边界频繁开关连接。
        if (bufferedUs < Math.min(target / 3, 3000000L)) urgent = true;
        else if (bufferedUs >= Math.min(target / 2, 6000000L)) urgent = false;
        full = bufferedUs >= target * 3 / 4;
    }

    void pause(boolean value) {
        paused = value;
    }

    void seek() {
        full = false;
        urgent = true;
    }

    boolean idle() {
        return paused || full;
    }

    int lanes() {
        if (idle()) return 1;
        if (fixed()) return constrained ? Math.min(2, fixed) : fixed;
        if (constrained) return 2;
        return urgent ? NetworkConcurrency.SMB_MAX : demand >= (3L << 20) ? 4 : 2;
    }

    int requests(int normal) {
        if (constrained) return Math.min(normal, 8);
        if (fixed()) return fixed;
        if (idle()) return Math.min(normal, 8);
        return urgent && demand >= (3L << 20) ? 64 : urgent ? 32 : normal;
    }

    // 单流已有充足余量时，长连接比反复建立区间请求更合适。
    boolean singleStream(double bytesPerSecond) {
        return bytesPerSecond >= Math.max(24L << 20, demand * 2.0);
    }

    boolean enough(double bytesPerSecond) {
        return !urgent && demand > 0 && bytesPerSecond >= demand * 1.5;
    }
}
