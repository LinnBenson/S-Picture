package io.todu.spicture;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.View;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.function.IntConsumer;

/** 原生滑动条处理触摸、键盘和无障碍操作，刻度与触摸共用同一段有效宽度。 */
final class SettingsSlider extends SeekBar implements SeekBar.OnSeekBarChangeListener {
    private final Gallery g;
    private final TextView value;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int track = AppTheme.color(0xffd8e4ef, 0xff394e64);
    private final int tick = AppTheme.color(0xff89a2bb, 0xff8aa4bf);
    private final String[] labels;
    private final IntConsumer commit;
    private int saved;
    private boolean dragging;

    SettingsSlider(Gallery gallery, TextView value, String[] labels, int index, IntConsumer commit) {
        super(gallery);
        g = gallery;
        this.value = value;
        this.labels = labels;
        this.commit = commit;
        saved = index;
        setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        setBackground(null);
        setThumb(null);
        setProgressDrawable(null);
        setPadding(g.dp(14), 0, g.dp(12), 0);
        setMax(labels.length - 1);
        setKeyProgressIncrement(1);
        setProgress(index);
        paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12,
                getResources().getDisplayMetrics()));
        showValue(getProgress());
        setOnSeekBarChangeListener(this);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int height = g.dp(48) + (int) Math.ceil(paint.getFontSpacing());
        setMeasuredDimension(resolveSize(g.dp(240), widthSpec), resolveSize(height, heightSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float left = getPaddingLeft(), right = getWidth() - getPaddingRight();
        float gap = (right - left) / (getMax() - getMin());
        float x = left + (getProgress() - getMin()) * gap;
        float y = g.dp(16), radius = g.dp(3);
        paint.setColor(track);
        canvas.drawRoundRect(left, y - radius, right, y + radius, radius, radius, paint);
        paint.setColor(Screen.BLUE);
        canvas.drawRoundRect(left, y - radius, x, y + radius, radius, radius, paint);
        for (int i = getMin(); i <= getMax(); i++) {
            paint.setColor(i <= getProgress() ? Screen.ON_ACCENT : tick);
            float dot = Math.max(left + radius, Math.min(right - radius, left + (i - getMin()) * gap));
            canvas.drawCircle(dot, y, radius / 2, paint);
        }
        paint.setColor(Screen.BLUE);
        canvas.drawCircle(x, y, g.dp(isPressed() || isFocused() ? 12 : 10), paint);

        float baseline = g.dp(36) - paint.ascent();
        paint.setColor(Screen.MUTED);
        paint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(labels[0], left, baseline, paint);
        // 中间标签对准实际档位。窄屏或大字号时优先保留两端。
        int middle = getMax() / 2;
        float mid = left + middle * gap;
        float half = paint.measureText(labels[middle]) / 2 + g.dp(6);
        if (mid - half > left + paint.measureText(labels[0])
                && mid + half < right - paint.measureText(labels[getMax()])) {
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(labels[middle], mid, baseline, paint);
        }
        paint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(labels[getMax()], right, baseline, paint);
    }

    private void showValue(int step) {
        String text = labels[step];
        value.setText(text);
        setStateDescription(text);
    }

    @Override
    public void onProgressChanged(SeekBar bar, int step, boolean fromUser) {
        showValue(step);
        invalidate();
        // 拖动只更新预览，键盘和无障碍操作没有松手回调，直接保存。
        if (fromUser && !dragging) save();
    }

    @Override
    public void onStartTrackingTouch(SeekBar bar) {
        dragging = true;
    }

    @Override
    public void onStopTrackingTouch(SeekBar bar) {
        dragging = false;
        save();
    }

    private void save() {
        if (saved == getProgress()) return;
        saved = getProgress();
        commit.accept(saved);
    }
}
