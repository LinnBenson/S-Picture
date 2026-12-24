package io.todu.spicture;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;

/** 选中底色独立于按钮绘制，滑动时文字、图标和触控区保持原位。 */
final class SlidingRail extends LinearLayout {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF current = new RectF(), start = new RectF();
    private final Rect target = new Rect(), bounds = new Rect();
    private final int radius, halfWidth, bottom, thickness;
    private final ValueAnimator slide = ValueAnimator.ofFloat(0, 1);
    private View selected;

    SlidingRail(Gallery g, int color, int corner, boolean underline) {
        super(g);
        setGravity(Gravity.CENTER_VERTICAL);
        paint.setColor(color);
        radius = g.dp(corner);
        halfWidth = underline ? g.dp(8) : 0;
        bottom = g.dp(4);
        thickness = g.dp(3);
        slide.setDuration(205);
        slide.setInterpolator(PageMotion.EASE);
        slide.addUpdateListener(a -> {
            float p = a.getAnimatedFraction();
            current.set(start.left + (target.left - start.left) * p,
                    start.top + (target.top - start.top) * p,
                    start.right + (target.right - start.right) * p,
                    start.bottom + (target.bottom - start.bottom) * p);
            invalidate();
        });
    }

    private int priorWidth, priorHeight;

    void select(View view) {
        selected = view;
        if (isAttachedToWindow() && isLaidOut() && view.isLaidOut()) position(true);
        else requestLayout();
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        position(priorWidth == getWidth() && priorHeight == getHeight());
        priorWidth = getWidth();
        priorHeight = getHeight();
    }

    private void position(boolean animate) {
        if (selected == null || selected.getWidth() == 0) return;
        selected.getDrawingRect(bounds);
        offsetDescendantRectToMyCoords(selected, bounds);
        if (halfWidth > 0) {
            int x = bounds.centerX(), y = bounds.bottom - bottom;
            bounds.set(x - halfWidth, y - thickness, x + halfWidth, y);
        }
        if (bounds.equals(target) && animate && (slide.isRunning() || current.left == target.left && current.top == target.top
                && current.right == target.right && current.bottom == target.bottom)) return;
        slide.cancel();
        target.set(bounds);
        if (animate && !current.isEmpty() && ValueAnimator.areAnimatorsEnabled()) {
            start.set(current);
            slide.start();
        } else {
            current.set(target);
            invalidate();
        }
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        canvas.drawRoundRect(current, radius, radius, paint);
        super.dispatchDraw(canvas);
    }

    @Override protected void onDetachedFromWindow() {
        slide.cancel();
        super.onDetachedFromWindow();
    }
}
