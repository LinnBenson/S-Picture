package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.widget.SeekBar;

/** 系统负责拖动、滑块和无障碍操作，三段轨道直接按毫秒数绘制。 */
final class VideoSeekBar extends SeekBar {
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int buffered;

    VideoSeekBar(Gallery g) {
        super(g);
        setBackground(null);
        setContentDescription(tr(R.string.ui_playback_position));
        setProgressDrawable(new ColorDrawable(Color.TRANSPARENT));
        setSplitTrack(false);
        setThumbTintList(null);
        var thumb = g.shape(0xfff3f8ff, 7);
        thumb.setSize(g.dp(14), g.dp(14));
        thumb.setStroke(g.dp(1), 0xffc6def8);
        setThumb(thumb);
        setThumbOffset(g.dp(7));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeWidth(g.dp(4));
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
            float y = getHeight() / 2f;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            float start = rtl ? right : left;
            float end = rtl ? left : right;
            line.setColor(0x70afbac6);
            canvas.drawLine(start, y, end, y, line);
            int max = getMax();
            if (max > 0) {
                float step = (end - start) / max;
                if (buffered > getProgress()) {
                    line.setColor(0xff79baff);
                    canvas.drawLine(start, y, start + Math.min(max, buffered) * step, y, line);
                }
                if (getProgress() > 0) {
                    line.setColor(0xfff2f8ff);
                    canvas.drawLine(start, y, start + getProgress() * step, y, line);
                }
            }
        }
        super.onDraw(canvas);
    }
}
