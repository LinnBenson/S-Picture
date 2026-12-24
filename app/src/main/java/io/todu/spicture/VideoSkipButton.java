package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** 左右共用双三角图形，跳转秒数仍由无障碍描述和画面提示给出。 */
final class VideoSkipButton extends View {
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrows = new Path();
    private final boolean forward;
    private final float density;
    private float offset;
    private ValueAnimator pulse;

    VideoSkipButton(Gallery g, boolean forward, int seconds, Runnable click) {
        super(g);
        this.forward = forward;
        density = getResources().getDisplayMetrics().density;
        setContentDescription((forward ? tr(R.string.ui_forward) : tr(R.string.ui_back)) + seconds + tr(R.string.ui_seconds_unit));
        g.feedback(this, 24, Screen.BLUE);
        g.taps.bind(this, v -> {
            nudge();
            click.run();
        });
        setEnabled(false);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.8f);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        for (int x : new int[]{-9, 0}) {
            arrows.moveTo(x, -6.5f);
            arrows.lineTo(x + 9, 0);
            arrows.lineTo(x, 6.5f);
            arrows.close();
        }
    }

    private void nudge() {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        if (pulse == null) {
            pulse = new ValueAnimator();
            pulse.setDuration(180);
            pulse.addUpdateListener(a -> {
                offset = (float) a.getAnimatedValue();
                invalidate();
            });
        }
        pulse.cancel();
        pulse.setFloatValues(offset, 2.5f, 0);
        pulse.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (pulse != null) pulse.cancel();
        offset = 0;
        super.onDetachedFromWindow();
    }

    void color(int ink) {
        stroke.setColor(ink);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float unit = Math.min(density, Math.min(getWidth(), getHeight()) / 44f);
        int save = canvas.save();
        canvas.translate(getWidth() / 2f, (getHeight() + getPaddingTop() - getPaddingBottom()) / 2f);
        canvas.scale(forward ? unit : -unit, unit);
        canvas.translate(offset, 0);
        canvas.drawPath(arrows, stroke);
        canvas.restoreToCount(save);
    }
}
