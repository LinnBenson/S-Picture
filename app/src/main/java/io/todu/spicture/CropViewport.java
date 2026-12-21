package io.todu.spicture;

import android.animation.ValueAnimator;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** 裁切预览只改变显示坐标，框外像素仍可在下一次调整时取回。 */
final class CropViewport {
    final RectF selection = new RectF();
    private final RectF bounds = new RectF();
    final RectF clip = new RectF();
    final Matrix image = new Matrix();
    private final View view;
    private final float margin;
    private final ValueAnimator animation = new ValueAnimator();
    private float progress, scale = 1, x, y;
    private float fromScale, fromX, fromY, fromProgress;
    private float toScale, toX, toY, toProgress;
    private final RectF fixed = new RectF();
    private float span, anchorX, anchorY, initialScale;

    CropViewport(View view, float margin) {
        this.view = view;
        this.margin = margin;
        animation.setFloatValues(0, 1);
        animation.setInterpolator(new DecelerateInterpolator());
        animation.addUpdateListener(value -> {
            float t = value.getAnimatedFraction();
            progress = fromProgress + (toProgress - fromProgress) * t;
            scale = fromScale + (toScale - fromScale) * t;
            x = fromX + (toX - fromX) * t;
            y = fromY + (toY - fromY) * t;
            view.invalidate();
        });
    }

    boolean enlarged() {
        return progress > 0 || scale != 1 || x != 0 || y != 0;
    }

    boolean focused() {
        return progress >= 1;
    }

    void settle(boolean focus) {
        animation.cancel();
        progress = focus ? 1 : 0;
        scale = 1;
        x = y = 0;
        view.invalidate();
    }

    private float fit(RectF box) {
        float w = view.getWidth() - 2 * margin, h = view.getHeight() - 2 * margin;
        return Math.max(1, Math.min(w / box.width(), h / box.height()));
    }

    // 拖动时仅揭开遮罩，锁住当前画面。触点位移按这一帧的倍率换算。
    float lockForDrag() {
        animation.cancel();
        progress = 0;
        view.invalidate();
        return scale;
    }

    // 以第二根手指落下时的框为准，保留单指已经完成的调整。
    void beginPinch(MotionEvent event) {
        fixed.set(selection);
        initialScale = lockForDrag();
        span = distance(event);
        anchorX = ((event.getX(0) + event.getX(1)) * .5f - x) / scale;
        anchorY = ((event.getY(0) + event.getY(1)) * .5f - y) / scale;
    }

    private float distance(MotionEvent event) {
        return Math.max(1f, (float) Math.hypot(event.getX(1) - event.getX(0),
                event.getY(1) - event.getY(0)));
    }

    // 由起始跨度直接求倍率，避免逐帧累乘误差。移动图片时四条边始终覆盖裁切框。
    void pinch(MotionEvent event, RectF frame, RectF box) {
        float minimum = Math.max(fixed.width() / frame.width(), fixed.height() / frame.height());
        float maximum = Math.max(initialScale, 16f * Math.max(1f, minimum));
        scale = Math.max(minimum, Math.min(maximum, initialScale * distance(event) / span));
        float focusX = (event.getX(0) + event.getX(1)) * .5f;
        float focusY = (event.getY(0) + event.getY(1)) * .5f;
        x = Math.max(fixed.right - frame.right * scale,
                Math.min(fixed.left - frame.left * scale, focusX - anchorX * scale));
        y = Math.max(fixed.bottom - frame.bottom * scale,
                Math.min(fixed.top - frame.top * scale, focusY - anchorY * scale));
        box.set((fixed.left - x) / scale, (fixed.top - y) / scale,
                (fixed.right - x) / scale, (fixed.bottom - y) / scale);
    }

    void animate(boolean focus, RectF box) {
        animate(focus, box, 0);
    }

    void animate(boolean focus, RectF box, long delay) {
        animation.cancel();
        if (box.isEmpty()) return;
        // 连续拖动会打断上一次过渡，始终从当下的缩放和平移量接续。
        fromProgress = progress;
        fromScale = scale;
        fromX = x;
        fromY = y;
        toProgress = focus ? 1 : 0;
        toScale = focus ? fit(box) : 1;
        toX = focus ? view.getWidth() * .5f - toScale * box.centerX() : 0;
        toY = focus ? view.getHeight() * .5f - toScale * box.centerY() : 0;
        if (fromProgress == toProgress && fromX == toX && fromY == toY && fromScale == toScale) return;
        animation.setStartDelay(delay);
        animation.setDuration(focus ? 230 : 150);
        animation.start();
    }

    // 图像、遮罩、手柄及画笔共用同一套坐标，描边宽度不随放大倍数变化。
    void layout(RectF frame, RectF box, Matrix source) {
        image.set(source);
        bounds.set(frame);
        selection.set(box);
        if (enlarged()) {
            if (!animation.isStarted() && focused() && !box.isEmpty()) {
                scale = fit(box);
                x = view.getWidth() * .5f - scale * box.centerX();
                y = view.getHeight() * .5f - scale * box.centerY();
            }
            image.postScale(scale, scale);
            image.postTranslate(x, y);
            map(frame, bounds, scale, x, y);
            map(box, selection, scale, x, y);
        }
        clip.set(bounds.left + (selection.left - bounds.left) * progress,
                bounds.top + (selection.top - bounds.top) * progress,
                bounds.right + (selection.right - bounds.right) * progress,
                bounds.bottom + (selection.bottom - bounds.bottom) * progress);
        // 只裁掉屏幕外的绘制区域，保留完整图像边界供双指移动和缩放使用。
        if (!clip.intersect(0, 0, view.getWidth(), view.getHeight())) clip.setEmpty();
    }

    private static void map(RectF from, RectF to, float scale, float x, float y) {
        to.set(from.left * scale + x, from.top * scale + y,
                from.right * scale + x, from.bottom * scale + y);
    }
}
