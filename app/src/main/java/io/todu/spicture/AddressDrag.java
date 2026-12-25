package io.todu.spicture;

import android.view.MotionEvent;
import androidx.core.widget.NestedScrollView;
import android.view.View;
import android.widget.LinearLayout;
import java.util.function.IntConsumer;

/** 拖动期间只移动卡片的显示位置，松手后再提交一次地址顺序。 */
final class AddressDrag implements View.OnTouchListener, View.OnLongClickListener {
    private final LinearLayout rows;
    private final View row;
    private final IntConsumer drop;
    private NestedScrollView scroll;
    private float anchor, fingerY;
    private int startScroll, scrollStep;
    private final int[] location = new int[2];
    private final Runnable scrollFrame = this::scrollAtEdge;
    private int source, target;
    private boolean dragging;

    AddressDrag(LinearLayout rows, View row, IntConsumer drop) {
        this.rows = rows;
        this.row = row;
        this.drop = drop;
        // 卡片用背景绘制圆角，置顶时无需系统轮廓阴影。
        row.setOutlineProvider(null);
    }

    @Override public boolean onLongClick(View handle) {
        if (!handle.isPressed()) return false;
        source = target = rows.indexOfChild(row);
        if (source < 0) return false;
        dragging = true;
        for (var parent = rows.getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof NestedScrollView viewport) {
                scroll = viewport;
                startScroll = scroll.getScrollY();
                break;
            }
        }
        handle.getParent().requestDisallowInterceptTouchEvent(true);
        row.setTranslationZ(1f);
        return true;
    }

    @Override public boolean onTouch(View handle, MotionEvent event) {
        int action = event.getActionMasked();
        if (!dragging) {
            // 长按前保留普通点击与滚动，避免开始拖动时卡片跳到手指中心。
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE)
                anchor = event.getRawY();
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            fingerY = event.getRawY();
            follow(offset());
            if (scroll != null && action == MotionEvent.ACTION_MOVE) updateEdge();
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_POINTER_DOWN) {
            finish(handle, action == MotionEvent.ACTION_UP);
        }
        return true;
    }

    private float offset() {
        return fingerY - anchor + (scroll == null ? 0 : scroll.getScrollY() - startScroll);
    }

    // 长列表拖到上下边缘时接续滚动，手指停在原地也能跨屏换位。
    private void updateEdge() {
        scroll.getLocationOnScreen(location);
        float y = fingerY - location[1];
        int edge = Math.min(row.getHeight() / 2, scroll.getHeight() / 4);
        int direction = y < edge ? -1 : y > scroll.getHeight() - edge ? 1 : 0;
        if (direction == 0 && scrollStep != 0) row.removeCallbacks(scrollFrame);
        boolean idle = scrollStep == 0;
        scrollStep = direction * Math.max(1, row.getHeight() / 14);
        if (idle && scrollStep != 0) row.postOnAnimation(scrollFrame);
    }

    private void scrollAtEdge() {
        if (!dragging || scrollStep == 0 || !row.isAttachedToWindow()) return;
        int before = scroll.getScrollY();
        scroll.scrollBy(0, scrollStep);
        if (before == scroll.getScrollY()) {
            scrollStep = 0;
            return;
        }
        follow(offset());
        row.postOnAnimation(scrollFrame);
    }

    private void follow(float offset) {
        int last = rows.getChildAt(rows.getChildCount() - 1).getBottom();
        row.setTranslationY(Math.max(rows.getChildAt(0).getTop() - row.getTop(),
                Math.min(last - row.getBottom(), offset)));
        // 用未平移的布局坐标判定跨位，避免让位动画反过来触发换位。
        int next = source;
        if (offset < 0) {
            while (next > 0 && row.getY() < middle(next - 1)) next--;
        } else {
            float bottom = row.getY() + row.getHeight();
            while (next < rows.getChildCount() - 1 && bottom > middle(next + 1)) next++;
        }
        if (next == target) return;
        int step = row.getHeight() + ((LinearLayout.LayoutParams) row.getLayoutParams()).bottomMargin;
        for (int i = Math.min(target, next); i <= Math.max(target, next); i++) {
            if (i == source) continue;
            View other = rows.getChildAt(i);
            int shift = i < source && i >= next ? step : i > source && i <= next ? -step : 0;
            other.animate().translationY(shift).setDuration(140).start();
        }
        target = next;
    }

    private float middle(int index) {
        View item = rows.getChildAt(index);
        return item.getTop() + item.getHeight() / 2f;
    }

    private void finish(View handle, boolean commit) {
        dragging = false;
        row.removeCallbacks(scrollFrame);
        scrollStep = 0;
        scroll = null;
        handle.setPressed(false);
        handle.getParent().requestDisallowInterceptTouchEvent(false);
        row.setTranslationZ(0);
        for (int i = 0; i < rows.getChildCount(); i++) {
            View item = rows.getChildAt(i);
            item.animate().cancel();
            item.setTranslationY(0);
        }
        if (commit && source != target) drop.accept(target);
    }
}
