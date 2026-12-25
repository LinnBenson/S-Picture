package io.todu.spicture;

/** 目录请求只在主线程调度。慢请求独立结束，不占住其他已经空闲的名额。 */
final class ScanPace {
    static final int MAX = 3;
    int running;
    private int width = 2, quick;
    long revisitAt;

    int limit(boolean parallel, boolean busy) {
        return parallel && !busy ? width : 1;
    }

    void finished(long elapsed, boolean success) {
        running--;
        if (!success || elapsed >= 750) {
            width = Math.max(1, width - 1);
            quick = 0;
        } else if (elapsed < 180 && ++quick >= 3) {
            width = Math.min(MAX, width + 1);
            quick = 0;
        } else if (elapsed >= 180) quick = 0;
    }
}
