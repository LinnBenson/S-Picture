package io.todu.spicture;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.widget.ImageView;

/** 两块图形在三角形和暂停竖条之间连续变形，重播沿用独立图标。 */
final class VideoPlayButton extends ImageView {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path glyph = new Path();
    private final ValueAnimator morph = new ValueAnimator();
    private float fraction;
    private boolean playing, ended;

    VideoPlayButton(Gallery g, Runnable click) {
        super(g);
        g.feedback(this, 24, Screen.BLUE);
        g.taps.bind(this, v -> click.run());
        g.icon(this, R.drawable.ic_replay);
        setContentDescription(AppLanguage.tr(R.string.ui_play));
        ink.setPathEffect(new CornerPathEffect(1.35f));
        morph.setInterpolator(PageMotion.EASE);
        morph.addUpdateListener(a -> {
            fraction = (float) a.getAnimatedValue();
            invalidate();
        });
    }

    void color(Gallery g, int color) {
        ink.setColor(color);
        g.tint(this, color);
        invalidate();
    }

    void settle() {
        morph.cancel();
        animate().cancel();
        setAlpha(1f);
        fraction = playing ? 1 : 0;
        invalidate();
    }

    void state(boolean play, boolean replay, boolean motion) {
        if (ended == replay && playing == play) return;
        boolean changeReplay = ended != replay;
        ended = replay;
        playing = play;
        setContentDescription(AppLanguage.tr(replay ? R.string.ui_replay : play ? R.string.ui_pause : R.string.ui_play));
        if (!motion || !isLaidOut() || !isShown() || !ValueAnimator.areAnimatorsEnabled()) {
            settle();
        } else if (changeReplay) {
            settle();
            setAlpha(.4f);
            animate().alpha(1f).setDuration(120).setInterpolator(PageMotion.EASE).start();
        } else {
            // 连按时从当前轮廓折返，不等待上一段动画结束。
            morph.cancel();
            morph.setFloatValues(fraction, playing ? 1f : 0f);
            morph.setDuration(155);
            morph.start();
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        if (ended) {
            super.onDraw(canvas);
            return;
        }
        float t = fraction;
        float scale = Math.min(getWidth() - getPaddingLeft() - getPaddingRight(),
                getHeight() - getPaddingTop() - getPaddingBottom()) / 24f;
        int save = canvas.save();
        canvas.translate(getWidth() / 2f, (getHeight() + getPaddingTop() - getPaddingBottom()) / 2f);
        canvas.scale(scale, scale);
        glyph.rewind();
        glyph.moveTo(-6, -8);
        glyph.lineTo(1 - 3*t, -4 - 4*t);
        glyph.lineTo(1 - 3*t, 4 + 4*t);
        glyph.lineTo(-6, 8);
        glyph.close();
        glyph.moveTo(1 + t, -4 - 4*t);
        glyph.lineTo(8 - 2*t, -8*t);
        glyph.lineTo(8 - 2*t, 8*t);
        glyph.lineTo(1 + t, 4 + 4*t);
        glyph.close();
        if (t == 0) {
            glyph.rewind();
            glyph.moveTo(-6, -8);
            glyph.lineTo(8, 0);
            glyph.lineTo(-6, 8);
            glyph.close();
        }
        canvas.drawPath(glyph, ink);
        canvas.restoreToCount(save);
    }
}
