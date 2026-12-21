package io.todu.spicture;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.os.SystemClock;
import java.util.WeakHashMap;

/** 只调整封面前景的透明度，不改变图片、文字或卡片的测量尺寸。 */
final class CoverShade extends GradientDrawable {
    private static final int PLACEHOLDER = 232;
    private static final WeakHashMap<Bitmap, Sample> samples = new WeakHashMap<>();
    private record Sample(int generation, int alpha) {}

    private int from, target;
    private long started;
    private boolean fading;

    CoverShade(int height) {
        super(Orientation.TOP_BOTTOM, new int[] {
                0x00000000, 0x0c000000, 0x49000000, 0x82000000, 0xb3000000
        });
        setSize(-1, height);
        setAlpha(PLACEHOLDER);
    }

    // Glide 直接命中缓存时图片和前景同帧就位。清空时同步丢弃上个封面的过渡状态。
    void bind(Drawable drawable) {
        boolean transition = drawable instanceof TransitionDrawable;
        if (drawable instanceof TransitionDrawable layers && layers.getNumberOfLayers() > 0)
            drawable = layers.getDrawable(layers.getNumberOfLayers() - 1);
        target = drawable instanceof BitmapDrawable image ? alphaFor(image.getBitmap()) : PLACEHOLDER;
        from = getAlpha();
        started = -1;
        fading = transition && from != target;
        if (!fading) setAlpha(target);
    }

    @Override
    public void draw(Canvas canvas) {
        if (fading) {
            // 与图片一样从首次绘制开始计时，离屏预绑定不提前消耗淡入时间。
            long now = SystemClock.uptimeMillis();
            if (started < 0) started = now;
            float progress = Math.min(1f, (now - started) / (float) MediaLoad.FADE_MS);
            setAlpha(Math.round(from + (target - from) * progress));
            fading = progress < 1f;
        }
        super.draw(canvas);
    }

    // 仅在主线程绑定时读取小图。弱引用不延长封面寿命，位图池复用后按内容代次重算。
    private static int alphaFor(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled() || bitmap.getConfig() == Bitmap.Config.HARDWARE)
            return PLACEHOLDER;
        int generation = bitmap.getGenerationId();
        Sample cached = samples.get(bitmap);
        if (cached != null && cached.generation == generation) return cached.alpha;

        int width = bitmap.getWidth(), height = bitmap.getHeight();
        float visible = Math.min(height, width * WaterfallTile.MAX_PHOTO_RATIO);
        float bottom = (height + visible) * .5f;
        int sum = 0, peak = 0;
        // 按裁切后的可见下沿取三行，文字靠左，亮色局部也要计入对比度。
        for (int row = 0; row < 3; row++) {
            int y = Math.max(0, (int) (bottom - (row + .5f) * Math.min(visible, width * .32f) / 3));
            for (int col = 0; col < 5; col++) {
                int pixel = bitmap.getPixel((2 * col + 1) * width / 10, y);
                int value = brightness(pixel);
                sum += value;
                if (col < 4) peak = Math.max(peak, value);
            }
        }
        int alpha = strength(sum / 15, peak);
        samples.put(bitmap, new Sample(generation, alpha));
        return alpha;
    }

    static int brightness(int pixel) {
        int gray = (54 * ((pixel >>> 16) & 255) + 183 * ((pixel >>> 8) & 255)
                + 19 * (pixel & 255)) >> 8;
        int opacity = pixel >>> 24;
        // 透明区域会露出浅色棋盘格。
        return (gray * opacity + 225 * (255 - opacity)) / 255;
    }

    static int strength(int mean, int peak) {
        float light = Math.max(mean, mean * .55f + peak * .45f);
        return Math.round(110 + 145 * Math.min(1f, light / 220f));
    }
}
