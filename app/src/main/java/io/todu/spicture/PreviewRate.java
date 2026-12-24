package io.todu.spicture;

/** 每个服务器独立统计吞吐。并发读取按同一段墙钟时间计量，空闲间隔不算网络耗时。 */
final class PreviewRate {
    private long start, last, bytes;
    private int average, stable;
    private volatile int limit = 3;
    private volatile int ahead = 1;

    private int samples;

    synchronized void restore(int hint) {
        limit = hint >= 1 && hint <= PreviewQueue.MAX_THREADS ? hint : 3;
        ahead = limit >= 5 ? 3 : limit >= 4 ? 2 : 1;
    }

    synchronized int learned() { return samples >= 2 ? limit : 0; }

    synchronized void sample(int count, long began) {
        long now = System.nanoTime();
        if (start == 0 || began - last > 1_000_000_000L) {
            start = began;
            bytes = 0;
            stable = 0;
        }
        start = Math.min(start, began);
        last = now;
        bytes += count;
        long elapsed = now - start;
        if (elapsed < 250_000_000L && bytes < (2L << 20)) return;
        int rate = (int) Math.min(1_000_000, bytes * 1_000_000_000.0 / elapsed / 1024);
        bytes = 0;
        start = now;
        samples++;
        average = average == 0 ? rate : (average * 3 + rate) / 4;
        // 慢连接快速降档，连续两个窗口恢复后再逐步提高并发。
        int target = average < 160 ? 1 : average < 480 ? 2 : average < 1600 ? 3
                : average < 4096 ? 4 : average < 8192 ? 5 : 6;
        if (target <= limit) {
            limit = target;
            stable = 0;
        } else if (++stable >= 2) {
            limit++;
            stable = 0;
        }
        ahead = limit >= 5 ? 3 : limit >= 4 ? 2 : 1;
    }

    int visible(int ceiling) { return Math.min(limit, ceiling); }

    int nearby(int ceiling) { return Math.min(ahead, visible(ceiling)); }
}
