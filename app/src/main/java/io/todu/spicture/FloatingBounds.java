package io.todu.spicture;

/** 悬浮窗尺寸使用像素，折叠或旋转时只收紧边界，不重置用户选择的大小。 */
final class FloatingBounds {
    private final int minWidth, minHeight;
    private float videoAspect;
    private float aspect;
    private int screenWidth, screenHeight;
    int x, y, width, height;

    FloatingBounds(int minWidth, int minHeight, float aspect) {
        this.minWidth = minWidth;
        this.minHeight = minHeight;
        // 极宽或极高的视频留出控件空间，画面仍由播放器按原比例居中。
        videoAspect = aspect;
    }

    void screen(int w, int h, int initialWidth, int initialHeight) {
        screenWidth = Math.max(1, w);
        screenHeight = Math.max(1, h);
        // 横屏播放竖视频时，不能为追随画面比例而把进度条压到无法操作。
        float narrowest = Math.min(minWidth, screenWidth) / (float) screenHeight;
        float widest = screenWidth / (float) Math.min(minHeight, screenHeight);
        aspect = Math.max(narrowest, Math.min(widest, videoAspect));
        if (width == 0) {
            scale(Math.min(Math.min(initialWidth, w * .8f), initialHeight * aspect));
            move(w - width - minWidth / 18, minHeight / 3);
        } else scale(width);
    }

    void videoAspect(float value) {
        videoAspect = value;
    }

    // 只恢复长边和相对位置，不能用上一条视频的横竖比例覆盖当前画面。
    void restore(int savedWidth, int savedHeight, float horizontal, float vertical) {
        if (savedWidth <= 0 || savedHeight <= 0) return;
        scale(Math.max(savedWidth, savedHeight) * Math.min(1f, aspect));
        move(Math.round(horizontal * (screenWidth - width)), Math.round(vertical * (screenHeight - height)));
    }

    float horizontal() {
        return screenWidth == width ? .5f : (float) x / (screenWidth - width);
    }

    float vertical() {
        return screenHeight == height ? .5f : (float) y / (screenHeight - height);
    }

    void move(int left, int top) {
        x = Math.max(0, Math.min(left, screenWidth - width));
        y = Math.max(0, Math.min(top, screenHeight - height));
    }

    void scale(float requested) {
        float max = Math.min(screenWidth, screenHeight * aspect);
        float min = Math.max(minWidth, minHeight * aspect);
        width = Math.min(screenWidth, Math.max(1, Math.round(Math.min(max, Math.max(min, requested)))));
        height = Math.min(screenHeight, Math.max(1, Math.round(width / aspect)));
        move(x, y);
    }

    // 沿窗口对角线投影，横向和纵向拖动都能调节大小。
    void stretch(int original, float dx, float dy) {
        scale(original + (dx * aspect + dy) * aspect / (aspect * aspect + 1));
    }
}
