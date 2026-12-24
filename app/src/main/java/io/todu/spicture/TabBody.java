package io.todu.spicture;

import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.widget.LinearLayout;

/** 平时只挂载当前页。确认横向意图后再接管，让列表继续处理纵向滚动和下拉刷新。 */
final class TabBody extends LinearLayout {
    private final Gallery gallery;
    private final int tab, slop;
    private float startX, startY;
    private boolean eligible, dragging;

    TabBody(Gallery gallery, int tab) {
        super(gallery);
        this.gallery = gallery;
        this.tab = tab;
        slop = ViewConfiguration.get(gallery).getScaledTouchSlop();
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_VERTICAL);
    }

    private boolean canStart(MotionEvent event) {
        float x = event.getX();
        if (!gallery.canSwipeTabs() || event.getPointerCount() != 1) return false;
        var insets = getRootWindowInsets();
        int left = gallery.dp(24), right = left;
        if (insets != null) {
            var edges = insets.getInsets(WindowInsets.Type.systemGestures());
            left = Math.max(left, edges.left);
            right = Math.max(right, edges.right);
        }
        // 预留右侧快速索引和设置页开关的拖动区域。
        right = Math.max(right, gallery.dp(tab == 2 ? 88 : 40));
        if (tab == 2 && getLayoutDirection() == LAYOUT_DIRECTION_RTL) left = Math.max(left, gallery.dp(88));
        return x > left && x < getWidth() - right;
    }

    private int target(float dx) {
        int direction = dx < 0 ? 1 : -1;
        return tab + (getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -direction : direction);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                startX = event.getRawX();
                startY = event.getRawY();
                eligible = canStart(event);
                dragging = false;
            }
            case MotionEvent.ACTION_MOVE -> track(event);
            default -> eligible = false;
        }
        return dragging;
    }

    private void track(MotionEvent event) {
        if (!eligible || dragging) return;
        float dx = event.getRawX() - startX;
        float dy = Math.abs(event.getRawY() - startY);
        if (event.getPointerCount() != 1 || !gallery.canSwipeTabs()
                || event.getEventTime() - event.getDownTime() >= ViewConfiguration.getLongPressTimeout()) {
            eligible = false;
            return;
        }
        if (Math.max(Math.abs(dx), dy) <= slop) return;
        int next = target(dx);
        if (Math.abs(dx) < dy * 1.6f || next < 0 || next > 2) {
            eligible = false;
            return;
        }
        dragging = true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) return eligible;
        if (action == MotionEvent.ACTION_MOVE) track(event);
        else if (action != MotionEvent.ACTION_UP) eligible = false;
        if (!dragging) return eligible;
        float dx = event.getRawX() - startX;
        if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() == 1) return true;
        dragging = eligible = false;
        int next = target(dx);
        // 慢滑按距离判定，快速短扫也可切页。折叠屏展开后限制所需距离。
        float threshold = Math.min(gallery.dp(84), getWidth() * .16f);
        long elapsed = Math.max(1, event.getEventTime() - event.getDownTime());
        float distance = Math.abs(dx);
        boolean flick = distance >= gallery.dp(28) && distance * 1000f / elapsed >= gallery.dp(480);
        boolean far = distance >= threshold || flick;
        if (action == MotionEvent.ACTION_UP && next >= 0 && next <= 2 && far
                && distance > Math.abs(event.getRawY() - startY) * 1.3f && gallery.canSwipeTabs()) {
            // 等抬手事件分发完毕再替换页面，忽略已离开或重建的页面。
            gallery.root.post(() -> {
                if (isAttachedToWindow() && gallery.canSwipeTabs()) gallery.selectTab(next);
            });
        }
        return true;
    }
}
