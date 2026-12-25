package io.todu.spicture;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import androidx.recyclerview.widget.RecyclerView;

/** 第二指落下后接管列表手势。一次捏合只跨一级，抬手前不再改变列数。 */
final class WaterfallZoom extends RecyclerView.SimpleOnItemTouchListener {
    private final Tiles tiles;
    private final int slop;
    private float start;

    WaterfallZoom(Tiles tiles) {
        this.tiles = tiles;
        slop = ViewConfiguration.get(tiles.g).getScaledTouchSlop() * 2;
    }

    @Override public boolean onInterceptTouchEvent(RecyclerView grid, MotionEvent event) {
        if (event.getActionMasked() != MotionEvent.ACTION_POINTER_DOWN || event.getPointerCount() != 2
                || grid.getChildCount() == 0 || tiles.g.viewer != null) return false;
        start = distance(event);
        grid.requestDisallowInterceptTouchEvent(true);
        return true;
    }

    @Override public void onTouchEvent(RecyclerView grid, MotionEvent event) {
        if (event.getActionMasked() != MotionEvent.ACTION_MOVE || event.getPointerCount() != 2) {
            if (event.getActionMasked() != MotionEvent.ACTION_POINTER_DOWN || event.getPointerCount() != 2)
                start = 0;
            return;
        }
        if (start <= 0) return;
        int next = step(tiles.multiplier(), start, distance(event), slop);
        if (next == tiles.multiplier()) return;
        start = 0;
        float x = (event.getX(0) + event.getX(1)) / 2;
        float y = (event.getY(0) + event.getY(1)) / 2;
        resize(grid, next, x, y);
    }

    private static float distance(MotionEvent event) {
        return (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
    }

    // 同时限制相对变化和实际移动距离，避免双指轻触误切换。
    static int step(int current, float from, float to, int slop) {
        float threshold = Math.max(slop, from * .18f);
        if (from - to >= threshold) return Math.min(3, current + 1);
        if (to - from >= threshold) return Math.max(1, current - 1);
        return current;
    }

    private void resize(RecyclerView grid, int next, float x, float y) {
        if (grid.isComputingLayout() || !(grid.getLayoutManager() instanceof WaterfallLayout layout)) return;
        View focus = grid.findChildViewUnder(x, y);
        if (focus == null) {
            // 双指中心可能落在卡片间隙或动画中的空白处。
            double best = Double.MAX_VALUE;
            for (int i = 0; i < grid.getChildCount(); i++) {
                View child = grid.getChildAt(i);
                double distance = Math.hypot(child.getX() + child.getWidth() / 2f - x,
                        child.getY() + child.getHeight() / 2f - y);
                if (distance < best) {
                    focus = child;
                    best = distance;
                }
            }
        }
        if (focus == null) return;
        int row = grid.getChildAdapterPosition(focus);
        if (row < 0) return;
        // 位于列表开头时保持首行完整，中途浏览按焦点在卡片中的相对高度恢复位置。
        boolean top = PhotoAnchor.atTop(grid);
        int offset = Math.round(y - (y - focus.getY()) * tiles.multiplier() / next) - grid.getPaddingTop();
        grid.stopScroll();
        if (grid.getItemAnimator() != null) grid.getItemAnimator().endAnimations();
        TileTransition.prepareZoom(grid, tiles);
        tiles.resizeColumns(next);
        layout.setSpanCount(tiles.columns);
        layout.scrollToPositionWithOffset(top ? 0 : row, top ? 0 : offset);
        tiles.refreshViewport();
    }
}
