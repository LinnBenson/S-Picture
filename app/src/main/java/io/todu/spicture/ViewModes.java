package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.animation.ValueAnimator;
import android.graphics.*;
import android.view.*;
import android.widget.*;

/** 视觉轨道比触控区窄。两组切换共用同一套间距和选中样式。 */
final class ViewModes extends LinearLayout {
    private final Gallery g;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int selected;
    private float position;
    private ValueAnimator slide;

    private ViewModes(Gallery g, int selected, int from) {
        super(g);
        this.g = g;
        this.selected = selected;
        position = from;
        setWillNotDraw(false);
        if (from != selected) {
            slide = ValueAnimator.ofFloat(from, selected);
            slide.setDuration(175);
            slide.addUpdateListener(
                    a -> {
                        position = (float) a.getAnimatedValue();
                        invalidate();
                    });
        }
    }

    static void attach(Gallery g, LinearLayout body, LinearLayout title) {
        var view = new ViewModes(g, g.flow ? 1 : 0, g.previousView);
        g.previousView = g.flow ? 1 : 0;
        for (int i = 0; i < 2; i++) {
            boolean flow = i == 1;
            var icon =
                    g.button(
                            flow ? R.drawable.ic_flow : R.drawable.ic_grid,
                            flow ? tr(R.string.ui_waterfall) : tr(R.string.ui_timeline),
                            () -> {
                                if (g.flow == flow) return;
                                g.flow = flow;
                                g.prefs.edit().putBoolean("flow", flow).apply();
                                g.render();
                            });
            g.pad(icon, 14, 14);
            g.tint(icon, g.flow == flow ? Screen.BLUE : Screen.MUTED);
            view.option(icon);
        }
        title.addView(view, g.dp(100), g.dp(48));
        if (g.flow) return;
        var dates = new ViewModes(g, g.level, g.previousLevel < 0 ? g.level : g.previousLevel);
        g.previousLevel = g.level;
        for (int i = 0; i < 3; i++) {
            int level = i;
            var text = g.label(new String[] {tr(R.string.ui_year), tr(R.string.ui_month), tr(R.string.ui_day)}[i], 15, i == g.level);
            text.setTextColor(i == g.level ? Screen.BLUE : Screen.MUTED);
            text.setGravity(Gravity.CENTER);
            g.feedback(text);
            g.taps.bind(
                    text,
                    v -> {
                        if (g.level == level) return;
                        g.level = level;
                        g.prefs.edit().putInt("timelineLevel", level).apply();
                        g.render();
                    });
            dates.option(text);
        }
        if (g.width() >= 680) {
            var lp = new LinearLayout.LayoutParams(g.dp(216), g.dp(48));
            lp.rightMargin = g.dp(16);
            title.addView(dates, 1, lp);
        } else {
            var lp = new LinearLayout.LayoutParams(-1, g.dp(48));
            lp.setMargins(g.dp(Screen.GUTTER), 0, g.dp(Screen.GUTTER), 0);
            body.addView(dates, lp);
        }
    }

    private void option(View child) {
        child.setSelected(getChildCount() == selected);
        g.selectable(child);
        addView(child, new LinearLayout.LayoutParams(0, -1, 1));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (slide != null) slide.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (slide != null) slide.cancel();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float step = (float) getWidth() / getChildCount();
        float x = (getLayoutDirection() == LAYOUT_DIRECTION_RTL
                ? getChildCount() - 1 - position : position) * step;
        // 复用标题栏已有的磨砂底色，轨道只做半透明叠色。
        int inset = g.dp(6), gap = g.dp(3);
        float radius = (getHeight() - 2f * inset) / 2;
        paint.setColor(AppTheme.color(0x70b6c9dc, 0x99101924));
        c.drawRoundRect(0, inset, getWidth(), getHeight() - inset, radius, radius, paint);
        paint.setColor(AppTheme.color(0xdfffffff, 0xdf283645));
        c.drawRoundRect(x + gap, inset + gap, x + step - gap, getHeight() - inset - gap,
                radius - gap, radius - gap, paint);
    }
}
