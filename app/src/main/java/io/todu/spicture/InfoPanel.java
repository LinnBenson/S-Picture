package io.todu.spicture;

import static android.view.Gravity.CENTER_HORIZONTAL;

import android.view.*;
import android.widget.*;

import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.core.widget.NestedScrollView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;

/** 非模态信息面板，随面板顶边调整媒体区域，照片不会被遮罩或裁剪。 */
final class InfoPanel {
    private final Viewer viewer;
    private final CoordinatorLayout container;
    private final LinearLayout panel;
    private final BottomSheetBehavior<LinearLayout> behavior = new BottomSheetBehavior<>();

    InfoPanel(Viewer viewer) {
        this.viewer = viewer;
        Gallery g = viewer.g;
        container = new CoordinatorLayout(g);
        panel = g.box(true);
        behavior.setMaxHeight(panelHeight(viewer.layer.getHeight()));
        panel.setBackground(g.panelBackground());
        panel.addView(g.panelHeader("信息", "收起信息", this::hide), -1, g.dp(52));
        NestedScrollView scroll = new NestedScrollView(g);
        scroll.addView(new Actions(g, viewer.m).details());
        g.flex(panel, scroll);
        var params =
                new CoordinatorLayout.LayoutParams(
                        Math.min(g.dp(Screen.PANEL_WIDTH), viewer.layer.getWidth()), -2);
        params.gravity = CENTER_HORIZONTAL;
        params.setBehavior(behavior);
        behavior.setHideable(true);
        behavior.setSkipCollapsed(true);
        behavior.setPeekHeight(0);
        behavior.setState(BottomSheetBehavior.STATE_HIDDEN);
        container.addView(panel, params);
        behavior.addBottomSheetCallback(
                new BottomSheetBehavior.BottomSheetCallback() {
                    @Override
                    public void onSlide(View sheet, float offset) {
                        resize();
                    }

                    @Override
                    public void onStateChanged(View sheet, int state) {
                        if (state == BottomSheetBehavior.STATE_HIDDEN) remove();
                        else if (state == BottomSheetBehavior.STATE_EXPANDED) resize();
                    }
                });
        viewer.layer.addView(container);
        panel.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (behavior.getState() == BottomSheetBehavior.STATE_EXPANDED) resize();
                });
        panel.addOnLayoutChangeListener(
                new View.OnLayoutChangeListener() {
                    @Override
                    public void onLayoutChange(
                            View v,
                            int left,
                            int top,
                            int right,
                            int bottom,
                            int ol,
                            int ot,
                            int or,
                            int ob) {
                        v.removeOnLayoutChangeListener(this);
                        v.postOnAnimation(
                                () -> {
                                    if (viewer.info == InfoPanel.this)
                                        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
                                });
                    }
                });
    }

    private int panelHeight(int height) {
        return Math.min(viewer.g.dp(330), Math.round(height * .51f));
    }

    void windowSize(int width, int height) {
        int next = panelHeight(height);
        int span = Math.min(width, viewer.g.dp(Screen.PANEL_WIDTH));
        var lp = panel.getLayoutParams();
        if (behavior.getMaxHeight() == next && lp.width == span) return;
        behavior.setMaxHeight(next);
        lp.width = span;

        panel.setLayoutParams(lp);
        if (behavior.getState() != BottomSheetBehavior.STATE_HIDDEN) viewer.reserve(next);
    }

    void resize() {
        if (viewer.info != this || panel.getHeight() == 0) return;
        int visible = Math.max(0, container.getHeight() - panel.getTop());
        viewer.reserve(visible);
    }

    void hide() {
        if (behavior.getState() == BottomSheetBehavior.STATE_HIDDEN) remove();
        else behavior.setState(BottomSheetBehavior.STATE_HIDDEN);
    }

    void remove() {
        if (viewer.info != this) return;
        viewer.info = null;
        viewer.layer.removeView(container);
        viewer.style();
    }
}
