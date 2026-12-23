package io.todu.spicture;

/** 前后各保留一张邻图，按等比缩放后的实际像素数给当前页留出解码空间。 */
final class PhotoBudget {
    private static final long MIB = 1L << 20;

    private static long free() {
        Runtime vm = Runtime.getRuntime();
        return vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
    }

    static int parallelism() {
        return free() < 64 * MIB ? 1 : 2;
    }

    static long limit() {
        return Math.min(24 * MIB, Math.min(Runtime.getRuntime().maxMemory() / 12, free() / 8));
    }

    // 只给当前放大的照片分配额外空间，预留解码临时缓冲和邻页所需内存。
    static long zoomPixels() {
        return Math.min(64 * MIB, free() / 3) / 4;
    }

    static boolean fits(int w, int h, int sourceWidth, int sourceHeight, long budget) {
        if (w <= 0 || h <= 0) return false;
        if (sourceWidth > 0 && sourceHeight > 0) {
            double scale = Math.min(1, Math.min((double) w / sourceWidth, (double) h / sourceHeight));
            w = (int) Math.ceil(sourceWidth * scale);
            h = (int) Math.ceil(sourceHeight * scale);
        }
        return (long) w * h <= budget / 4;
    }
}
