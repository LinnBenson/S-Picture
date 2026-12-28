package io.todu.spicture;

/** 跨会话只比较相同请求上限下的完整顺序读取，下一次建通道时才调整。 */
final class SftpWindow {
    final Sample paired = new Sample(32);
    final Sample medium = new Sample(64);
    final Sample large = new Sample(64);

    void restore(String pair, String mid, String big) {
        paired.restore(pair);
        medium.restore(mid);
        large.restore(big);
    }

    Sample sample(long length, int files) {
        if (length < (1L << 20) || files > 2) return null;
        if (files == 2) return paired;
        return length >= (8L << 20) ? large : medium;
    }

    static final class Sample {
        private final int max;
        private int requests, remaining;
        private double baseline;

        Sample(int max) {
            this.max = requests = max;
        }

        synchronized int requests() { return requests; }

        synchronized String state() {
            return requests + ":" + remaining + ":" + baseline;
        }

        synchronized void restore(String state) {
            String[] parts = state.split(":");
            if (parts.length != 3) return;
            try {
                int count = Integer.parseInt(parts[0]), left = Integer.parseInt(parts[1]);
                double rate = Double.parseDouble(parts[2]);
                if ((count != max && count != max / 2) || left < 0 || left > 8
                        || !Double.isFinite(rate) || rate < 0) return;
                requests = count;
                remaining = left;
                baseline = rate;
            } catch (NumberFormatException ignored) {
                // 无效状态从自动档上限重新采样。
            }
        }

        // 低一档的吞吐若不低于原来的 95%，保留较小窗口。每八个样本重新比较。
        synchronized void record(int used, double rate) {
            if (used != requests || rate <= 0 || !Double.isFinite(rate)) return;
            if (remaining > 0) {
                if (--remaining == 0) requests = max;
                return;
            }
            if (requests == max) {
                baseline = rate;
                requests = max / 2;
            } else {
                if (rate < baseline * .95) requests = max;
                remaining = 8;
            }
        }
    }
}
