package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;

/** 两个方向共用一条弧线，只翻转箭头，秒数始终正向显示。 */
final class VideoSkipButton extends View {
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint number = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrow = new Path();
    private final boolean forward;
    private final String label;
    private final float baseline;

    VideoSkipButton(Gallery g, boolean forward, int seconds, Runnable click) {
        super(g);
        this.forward = forward;
        setContentDescription((forward ? tr(R.string.ui_forward) : tr(R.string.ui_back)) + seconds + tr(R.string.ui_seconds_unit));
        g.feedback(this, 24, Screen.BLUE);
        g.taps.bind(this, v -> click.run());
        setEnabled(false);
        stroke.setColor(android.graphics.Color.WHITE);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.65f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        arrow.moveTo(3.5f, 3.5f);
        arrow.lineTo(3.5f, 9);
        arrow.lineTo(9, 9);
        // 自定义长时间间隔优先使用整分钟或整小时，避免数字挤出图标。
        label = seconds >= 3600 && seconds % 3600 == 0 ? seconds / 3600 + "h"
                : seconds >= 120 && seconds % 60 == 0 ? seconds / 60 + "m"
                : Integer.toString(seconds);
        number.setColor(android.graphics.Color.WHITE);
        number.setTypeface(Typeface.DEFAULT_BOLD);
        number.setTextAlign(Paint.Align.CENTER);
        number.setTextSize(9);
        float width = number.measureText(label);
        if (width > 13) number.setTextSize(9 * 13 / width);
        baseline = 14 - (number.ascent() + number.descent()) / 2;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float unit = Math.min(getWidth(), getHeight()) / 44f;
        canvas.save();
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        canvas.scale(unit, unit);
        canvas.translate(-12, -12);
        if (forward) canvas.scale(-1, 1, 12, 12);
        canvas.drawArc(3, 3, 21, 21, 200, 313, false, stroke);
        canvas.drawPath(arrow, stroke);
        if (forward) canvas.scale(-1, 1, 12, 12);
        canvas.drawText(label, 12, baseline, number);
        canvas.restore();
    }
}
