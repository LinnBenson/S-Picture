package io.todu.spicture;

/** 小范围并发探测。只使用实际完成的工作量，定期重测相邻档，历史值不封顶。 */
final class AdaptiveWindow {
    private int width, previous, hold;
    private double baseline;
    private boolean lower;

    private final int maximum;
    private AdaptiveWindow photos, large;

    AdaptiveWindow(int initial) {
        this(initial, 4);
    }

    private AdaptiveWindow(int initial, int maximum) {
        this.maximum = maximum;
        width = initial;
    }

    // 普通照片和大文件的并发上限不同，不能用小图的四路样本决定双路队列。
    synchronized AdaptiveWindow files(long bytes, boolean singleStream) {
        if (bytes < (2L << 20) || bytes >= (32L << 20)) return this;
        if (bytes < (8L << 20)) {
            int limit = singleStream ? 4 : 2;
            if (photos == null || photos.maximum != limit) photos = new AdaptiveWindow(limit, limit);
            return photos;
        }
        if (large == null) large = new AdaptiveWindow(2, 2);
        return large;
    }

    synchronized String fileState() {
        return state() + "/" + (photos == null ? "" : photos.state()) + "/" + (large == null ? "" : large.state());
    }

    synchronized void restoreFiles(String saved, boolean singleStream) {
        String[] values = saved.split("/", -1);
        restore(values[0]);
        if (values.length != 3) return;
        if (!values[1].isEmpty()) files(2L << 20, singleStream).restore(values[1]);
        if (!values[2].isEmpty()) files(8L << 20, singleStream).restore(values[2]);
    }

    synchronized int width() { return width; }

    synchronized void record(int used, double rate) {
        if (used != width || !Double.isFinite(rate) || rate <= 0) return;
        if (hold > 0) {
            hold--;
            return;
        }
        if (previous != 0) {
            // 提升不到 5% 就选择较少的通道。稳定后每隔几批重新观察。
            boolean improved = width > previous ? rate >= baseline * 1.05 : rate >= baseline * .95;
            if (!improved) width = previous;
            lower = !lower;
            previous = 0;
            baseline = 0;
            hold = improved ? 2 : 5;
            return;
        }
        previous = width;
        baseline = rate;
        if (width == maximum) lower = true;
        if (width == 1) lower = false;
        width += lower ? -1 : 1;
    }

    synchronized void slow(int used) {
        if (used != width) return;
        width = Math.max(1, width / 2);
        previous = 0;
        baseline = 0;
        lower = false;
        hold = 2;
    }

    synchronized String state() {
        return width + ":" + previous + ":" + hold + ":" + baseline + ":" + (lower ? 1 : 0);
    }

    synchronized void restore(String value) {
        String[] parts = value.split(":");
        if (parts.length != 5) return;
        try {
            int w = Integer.parseInt(parts[0]), p = Integer.parseInt(parts[1]), h = Integer.parseInt(parts[2]);
            double rate = Double.parseDouble(parts[3]);
            if (w < 1 || w > maximum || p < 0 || p > maximum || h < 0 || h > 5
                    || !Double.isFinite(rate) || rate < 0 || p != 0 && Math.abs(w - p) != 1) return;
            width = w;
            previous = p;
            hold = h;
            baseline = rate;
            lower = "1".equals(parts[4]);
        } catch (NumberFormatException ignored) {
            // 损坏的提示不影响本次传输。
        }
    }
}
