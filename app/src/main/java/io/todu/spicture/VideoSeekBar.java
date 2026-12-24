package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.widget.SeekBar;

/** 系统负责拖动和无障碍操作，滑块和三段轨道按毫秒数绘制。 */
final class VideoSeekBar extends SeekBar {
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int buffered, track, cache, played;
    private final float density;
    private float radius;
    private android.animation.ValueAnimator resize;

    VideoSeekBar(Gallery g) {
        super(g);
        setBackground(null);
        setContentDescription(tr(R.string.ui_playback_position));
        setProgressDrawable(new ColorDrawable(Color.TRANSPARENT));
        setSplitTrack(false);
        setThumbTintList(null);
        density = getResources().getDisplayMetrics().density;
        radius = 4 * density;
        // 滑块随轨道一起绘制，尺寸变化时不重新测量时间轴。
        setThumb(null);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeWidth(2.5f * density);
    }

    void style(boolean compact) {
        track = compact ? 0x70afbac6 : (Screen.MUTED & 0xffffff) | 0x48000000;
        cache = compact ? 0xff79baff : (Screen.BLUE & 0xffffff) | 0x80000000;
        played = compact ? 0xfff2f8ff : Screen.BLUE;
        invalidate();
    }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        if (density == 0) return;
        float target = (isPressed() ? 6 : 4) * density;
        if (resize != null) resize.cancel();
        if (radius == target || !isShown() || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
            radius = target;
            invalidate();
            return;
        }
        if (resize == null) {
            resize = new android.animation.ValueAnimator();
            resize.setDuration(120);
            resize.setInterpolator(PageMotion.EASE);
            resize.addUpdateListener(a -> {
                radius = (float) a.getAnimatedValue();
                invalidate();
            });
        }
        resize.setFloatValues(radius, target);
        resize.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (resize != null) resize.cancel();
        radius = 4 * density;
        super.onDetachedFromWindow();
    }

    void bufferTo(int millis) {
        if (buffered == millis) return;
        buffered = millis;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float left = getPaddingLeft(), right = getWidth() - getPaddingRight();
        if (right > left) {
            float y = (getHeight() + getPaddingTop() - getPaddingBottom()) / 2f;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            float start = rtl ? right : left;
            float end = rtl ? left : right;
            line.setColor(track);
            canvas.drawLine(start, y, end, y, line);
            int max = getMax();
            if (max > 0) {
                float step = (end - start) / max;
                if (buffered > getProgress()) {
                    line.setColor(cache);
                    canvas.drawLine(start, y, start + Math.min(max, buffered) * step, y, line);
                }
                if (getProgress() > 0) {
                    line.setColor(played);
                    canvas.drawLine(start, y, start + getProgress() * step, y, line);
                }
            }
            float progress = max > 0 ? (float) getProgress() / max : 0;
            line.setColor(played);
            canvas.drawCircle(start + (end - start) * progress, y, radius, line);
        }
        super.onDraw(canvas);
    }
}
