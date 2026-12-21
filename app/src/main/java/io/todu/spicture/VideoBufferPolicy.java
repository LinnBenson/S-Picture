package io.todu.spicture;

/** 按平均码率估算前后缓冲，预读时长仍由用户设置控制。 */
record VideoBufferPolicy(int bytes, int backMs, int resumeMs, boolean highRate) {
    private static final int MIB = 1 << 20;

    static int ceiling(long heap) {
        return (int) Math.max(8L * MIB, Math.min(96L * MIB, heap / 6));
    }

    static VideoBufferPolicy current(long size, long durationMs, long reserved) {
        Runtime vm = Runtime.getRuntime();
        long available = vm.maxMemory() - vm.totalMemory() + vm.freeMemory() + reserved;
        return forStream(size, durationMs, vm.maxMemory(), available);
    }

    static VideoBufferPolicy forStream(long size, long durationMs, long heap, long available) {
        // 尚未取得时长时不能根据文件大小推断码率，先给向前播放留出余量。
        double rate = durationMs > 0 && size > 0 ? size * 1000.0 / durationMs : 0;
        boolean high = rate >= 3 * MIB;
        int maximum = high ? ceiling(heap) : Math.min(64 * MIB, ceiling(heap));
        int limit = (int) Math.max(8L * MIB, Math.min(maximum, available / 3));
        // 回退最多使用约四分之一的空间，高码率时不额外保留整个关键帧组。
        int back = rate == 0 ? 3000 : (int) Math.min(10000, limit * 250.0 / rate);
        int resume = high ? 2000 : 1250;
        if (rate > 0) resume = Math.min(resume, (int) Math.max(350, limit * 500.0 / rate));
        return new VideoBufferPolicy(limit, back, resume, high);
    }

    // 仅播放中的大跨度跳转允许选用随后 350 毫秒内的关键帧，首尾和暂停定位保持精确。
    static boolean fastSeek(boolean playing, int from, int target, int duration) {
        return playing && target > 0 && target < duration - 350 && Math.abs((long) target - from) >= 5000;
    }
}
