package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.Color;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/** 悬浮窗的装饰和手势。播放控件仍由 Playback 持有，拖动不会触发视频定位。 */
final class FloatingPanel extends FrameLayout {
    final LinearLayout bar;
    private final FrameLayout chrome;
    private final FloatingBounds bounds;
    private final Runnable layoutWindow, saveBounds;
    private final int slop;
    private float downX, downY;
    private int left, top, width;
    private boolean moved, scheduled;

    FloatingPanel(Gallery g, FloatingBounds bounds, Runnable layoutWindow, Runnable saveBounds, Runnable close) {
        super(g);
        this.bounds = bounds;
        this.layoutWindow = layoutWindow;
        this.saveBounds = saveBounds;
        slop = ViewConfiguration.get(g).getScaledTouchSlop();
        setBackground(g.shape(Color.BLACK, 20));
        setClipToOutline(true);
        var border = g.shape(Color.TRANSPARENT, 20);
        border.setStroke(g.dp(1.5f), 0xbbe1edfa);
        setForeground(border);
        setMotionEventSplittingEnabled(false);
        chrome = new FrameLayout(g);
        addView(chrome, -1, -1);

        var grip = new View(g);
        grip.setBackground(g.shape(0xcceef5ff, 2));
        var gripParams = new LayoutParams(g.dp(36), g.dp(4), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        gripParams.topMargin = g.dp(10);
        chrome.addView(grip, gripParams);

        var dismiss = g.button(R.drawable.ic_close, tr(R.string.ui_close_floating_window), close);
        g.tint(dismiss, Color.WHITE);
        dismiss.setBackground(new android.graphics.drawable.InsetDrawable(
                g.shape(0x99000000, 13), g.dp(9)));
        g.pad(dismiss, 13, 13);
        chrome.addView(dismiss, new LayoutParams(g.dp(44), g.dp(44), Gravity.TOP | Gravity.RIGHT));

        bar = g.box(true);
        bar.setGravity(Gravity.BOTTOM);
        bar.setPadding(g.dp(5), 0, g.dp(5), g.dp(5));
        bar.setBackground(Playback.controlShade());
        chrome.addView(bar, new LayoutParams(-1, g.dp(106), Gravity.BOTTOM));

        var handle = g.button(R.drawable.ic_resize_corner, tr(R.string.ui_resize_floating_window), this::cycleSize);
        handle.setOnTouchListener((v, event) -> gesture(event, true));
        chrome.addView(handle, new LayoutParams(g.dp(46), g.dp(46), Gravity.BOTTOM | Gravity.RIGHT));
        setContentDescription(tr(R.string.ui_show_or_hide_controls));
        g.taps.bind(this, v -> chrome.setVisibility(chrome.getVisibility() == VISIBLE ? INVISIBLE : VISIBLE));
    }

    // 高频触摸只提交每帧最后一个位置，减少窗口重排和视频表面尺寸变更。
    private void scheduleLayout() {
        if (scheduled) return;
        scheduled = true;
        postOnAnimation(() -> {
            scheduled = false;
            if (isAttachedToWindow()) layoutWindow.run();
        });
    }

    private void cycleSize() {
        int old = bounds.width;
        bounds.scale(old * 1.25f);
        if (bounds.width == old) bounds.scale(0);
        saveBounds.run();
        scheduleLayout();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return gesture(event, false);
    }

    private boolean gesture(MotionEvent event, boolean sizing) {
        float dx = event.getRawX() - downX, dy = event.getRawY() - downY;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                downX = event.getRawX();
                downY = event.getRawY();
                left = bounds.x;
                top = bounds.y;
                width = bounds.width;
                moved = false;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (!moved && dx * dx + dy * dy < slop * slop) return true;
                moved = true;
                if (sizing) {
                    bounds.stretch(width, dx, dy);
                    bounds.move(left, top);
                } else bounds.move(left + Math.round(dx), top + Math.round(dy));
                scheduleLayout();
            }
            case MotionEvent.ACTION_UP -> {
                if (moved) saveBounds.run();
                else {
                    if (sizing) cycleSize();
                    else performClick();
                }
            }
        }
        return true;
    }
}
