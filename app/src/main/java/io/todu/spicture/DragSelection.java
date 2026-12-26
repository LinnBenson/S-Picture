package io.todu.spicture;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.recyclerview.widget.RecyclerView;

import java.util.BitSet;

/** 长按后按媒体顺序扩展选区，回拖时只撤销本次手势产生的变化。 */
final class DragSelection implements Runnable {
    private final Gallery g;
    private final int[] location = new int[2];
    private final BitSet changed = new BitSet();
    private RecyclerView grid;
    private float x, y, originX, originY;
    private int anchor, end, slop;
    private boolean select, moving, touching, cancelledChild, scheduled;

    DragSelection(Gallery gallery) {
        g = gallery;
    }

    void start(int index, boolean selecting) {
        if (!touching) return;
        grid = g.grid;
        anchor = end = index;
        select = selecting;
        originX = x;
        originY = y;
        slop = ViewConfiguration.get(g).getScaledTouchSlop();
        moving = cancelledChild = false;
        changed.clear();
    }

    void stop() {
        if (grid != null) grid.removeCallbacks(this);
        scheduled = false;
        grid = null;
    }

    boolean handle(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            stop();
            touching = true;
        }
        x = event.getX();
        y = event.getY();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_POINTER_DOWN) {
            if (action == MotionEvent.ACTION_UP && grid != null && moving) run();
            touching = false;
            stop();
            return false;
        }
        if (grid == null || action != MotionEvent.ACTION_MOVE) return false;
        if (!cancelledChild) {
            // 已在多选模式时原网格仍持有触摸，取消它的点击和滚动识别。
            cancelledChild = true;
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            g.getWindow().superDispatchTouchEvent(cancel);
            cancel.recycle();
        }
        if (!moving && Math.hypot(x - originX, y - originY) > slop) moving = true;
        if (moving) schedule();
        return true;
    }

    private void schedule() {
        if (scheduled) return;
        scheduled = true;
        grid.postOnAnimation(this);
    }

    @Override
    public void run() {
        scheduled = false;
        if (grid == null || !grid.isAttachedToWindow() || !g.selection.active
                || !(grid.getAdapter() instanceof Tiles tiles) || tiles.albums) return;
        int top = PullRefresh.viewportTop(grid, true);
        int bottom = grid.getHeight() - grid.getPaddingBottom();
        if (grid.getParent() instanceof View parent)
            bottom = Math.min(grid.getHeight(), parent.getHeight() - Math.round(grid.getY()));
        int height = bottom - top;
        if (height <= 0) return;
        grid.getLocationInWindow(location);
        float localY = y - location[1] - top;
        int edge = Math.min(height / 3, g.dp(52));
        float depth = localY < edge ? localY - edge : Math.max(0, localY - height + edge);
        if (edge > 0 && depth != 0 && grid.canScrollVertically(depth < 0 ? -1 : 1)) {
            int speed = Math.max(1, Math.round(g.dp(14) * Math.min(1, Math.abs(depth) / edge)));
            grid.scrollBy(0, depth < 0 ? -speed : speed);
            schedule();
        }
        View child = grid.findChildViewUnder(x - location[0], top + Math.max(0, Math.min(height - 1, localY)));
        if (child == null) return;
        int pos = grid.getChildAdapterPosition(child);
        if (pos < 0 || tiles.getItemViewType(pos) != 0) return;
        int target = tiles.rows.get(pos).index();
        if (target == end) return;
        // 快滑跨过多张时补齐中间项，跨过起点时先收回旧方向的选区。
        while (end != target) {
            int next = end + Integer.compare(target, end);
            if (Math.abs(next - anchor) < Math.abs(end - anchor)) {
                if (changed.get(end)) {
                    g.selection.toggle(g.photos.get(end));
                    changed.clear(end);
                }
            } else {
                Media item = g.photos.get(next);
                if (g.selection.contains(item) != select) {
                    g.selection.toggle(item);
                    changed.set(next);
                }
            }
            end = next;
        }
        tiles.refreshMarks(grid);
        g.selectionBar.update();
    }
}
