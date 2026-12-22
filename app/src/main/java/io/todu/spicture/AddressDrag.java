package io.todu.spicture;

import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import java.util.function.IntConsumer;

/** 拖动期间只移动卡片的显示位置，松手后再提交一次地址顺序。 */
final class AddressDrag implements View.OnTouchListener, View.OnLongClickListener {
    private final LinearLayout rows;
    private final View row;
    private final IntConsumer drop;
    private float anchor;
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
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)
            follow(event.getRawY() - anchor);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_POINTER_DOWN) {
            finish(handle, action == MotionEvent.ACTION_UP);
        }
        return true;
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
