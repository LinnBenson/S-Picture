package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.SeekBar;

/** 固定中心指针，刻度跟随手指转动。用十分之一度表示角度，反向拖动时不会累积误差。 */
final class RotationDial extends SeekBar {
    private static final int LIMIT = 450;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float unit, radius;
    private final int slop;
    private float downX, downY;
    private int initial;
    private boolean dragged, interrupted;
    private String label;

    RotationDial(Gallery g, CropCanvas stage) {
        super(g);
        unit = getResources().getDisplayMetrics().density;
        radius = 460 * unit;
        slop = ViewConfiguration.get(g).getScaledTouchSlop();
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(14 * unit);
        paint.setStrokeCap(Paint.Cap.ROUND);
        setContentDescription(tr(R.string.ui_fine_rotation_tap_angle_to_reset));
        setBackground(null);
        setThumb(null);
        setPadding(0, 0, 0, 0);
        setMax(LIMIT);
        setMin(-LIMIT);
        setKeyProgressIncrement(1);
        setProgress(stage.edit.tenths);
        updateLabel();
        setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) {
                updateLabel();
                stage.edit.tenths = value;
                stage.refresh();
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        setOnClickListener(v -> setProgress(0));
    }

    private void updateLabel() {
        int n = getProgress();
        int magnitude = Math.abs(n);
        label = (n < 0 ? "−" : "") + magnitude / 10 + "." + magnitude % 10 + "°";
        setStateDescription(label);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float center = getWidth() / 2f;
        float top = getHeight() / 2f - 2 * unit;
        paint.setColor(Screen.BLUE);
        canvas.drawText(label, center, top - 8 * unit, paint);
        float angle = getProgress() / 10f;
        float span = Math.min(center / 8f / unit + 2, 46);
        int first = Math.max(-45, (int) Math.floor(angle - span));
        int last = Math.min(45, (int) Math.ceil(angle + span));
        for (int degree = first; degree <= last; degree++) {
            double radians = Math.toRadians(angle - degree);
            float sin = (float) Math.sin(radians), cos = (float) Math.cos(radians);
            float x = center + radius * sin, y = top + radius * (1 - cos);
            boolean major = degree % 5 == 0;
            float length = (major ? 14 : 7) * unit;
            paint.setColor(degree == 0 ? Screen.BLUE : Screen.MUTED);
            paint.setAlpha(major ? 210 : 105);
            paint.setStrokeWidth((major ? 1.7f : 1f) * unit);
            canvas.drawLine(x, y, x - length * sin, y + length * cos, paint);
        }
        paint.setColor(Screen.BLUE);
        paint.setStrokeWidth(2.5f * unit);
        canvas.drawLine(center, top - 2 * unit, center, top + 20 * unit, paint);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) interrupted = false;
        if (interrupted) return true;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                downX = event.getX();
                downY = event.getY();
                initial = getProgress();
                dragged = false;
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            case MotionEvent.ACTION_MOVE -> {
                float dx = event.getX() - downX;
                if (!dragged) {
                    if (Math.abs(dx) < slop) return true;
                    downX += Math.copySign(slop, dx);
                    dx = event.getX() - downX;
                    dragged = true;
                }
                int value = initial + Math.round((float) Math.toDegrees(dx / radius) * 10);
                setProgress(value);
                if (value < -LIMIT || value > LIMIT) {
                    initial = getProgress();
                    downX = event.getX();
                }
            }
            case MotionEvent.ACTION_UP -> {
                if (!dragged && Math.abs(downX - getWidth() / 2f) < 36 * unit
                        && downY < getHeight() / 2f && Math.abs(event.getY() - downY) < slop)
                    performClick();
            }
            case MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> interrupted = true;
        }
        return true;
    }
}
