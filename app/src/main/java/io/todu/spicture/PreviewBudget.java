package io.todu.spicture;

import java.io.IOException;

/** 视频取帧和特殊图片预览限制网络读取量，命中缓存的区段不扣减。 */
final class PreviewBudget {
    private final java.util.function.BooleanSupplier foreground;
    private int used;

    PreviewBudget(java.util.function.BooleanSupplier foreground) {
        this.foreground = foreground;
    }

    // 预读只探测前几段数据，卡片进入视口后同一次请求可以继续读取。
    int remaining() {
        return (foreground.getAsBoolean() ? 12 << 20 : 2 << 20) - used;
    }

    synchronized int limit(int requested) throws IOException {
        int remaining = remaining();
        if (remaining <= 0) throw new IOException("已达到视频预览读取上限");
        return Math.min(remaining, requested);
    }

    synchronized void record(int bytes) {
        used += bytes;
    }

    synchronized boolean exhausted() {
        return remaining() <= 0;
    }
}
