package io.todu.spicture;

import android.os.Bundle;
import android.os.Parcelable;
import android.view.View;

import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.StaggeredGridLayoutManager;

/** 顶部重排以列表起点为准，中途浏览则由布局管理器维持可见内容的位置。 */
final class WaterfallLayout extends StaggeredGridLayoutManager {
    private final int baseColumns;
    private boolean fromStart;

    WaterfallLayout(int columns) {
        super(columns, RecyclerView.VERTICAL);
        baseColumns = columns;
        setGapStrategy(GAP_HANDLING_NONE);
    }

    // 临时缩放后只保留可见项位置，不把列数、分列索引和每列偏移带到下一个网格。
    @Override public Parcelable onSaveInstanceState() {
        if (getSpanCount() == baseColumns) return super.onSaveInstanceState();
        int first = Integer.MAX_VALUE;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            int row = getPosition(child);
            if (row >= 0 && getDecoratedBottom(child) > getPaddingTop()) first = Math.min(first, row);
        }
        var position = new Bundle();
        position.putInt("first", first == Integer.MAX_VALUE ? 0 : first);
        return position;
    }

    @Override public void onRestoreInstanceState(Parcelable state) {
        if (state instanceof Bundle position) {
            scrollToPositionWithOffset(position.getInt("first"), 0);
        } else if (getSpanCount() == baseColumns) {
            super.onRestoreInstanceState(state);
        }
    }

    @Override public boolean isAutoMeasureEnabled() {
        return false;
    }

    // 必须在旧位置仍有效时判断。插入首项后，原来的第一张照片已经不在第零行。
    final RecyclerView.AdapterDataObserver changes = new RecyclerView.AdapterDataObserver() {
        @Override public void onItemRangeInserted(int start, int count) { changing(start); }
        @Override public void onItemRangeRemoved(int start, int count) { changing(start); }
        @Override public void onItemRangeMoved(int from, int to, int count) { changing(Math.min(from, to)); }

        @Override public void onItemRangeChanged(int start, int count, Object payload) {
            if (payload != Selection.class) changing(start);
        }
    };

    void changing(int first) {
        if (getChildCount() == 0 || first > getPosition(getChildAt(getChildCount() - 1))) return;
        View head = getChildAt(0);
        if (fromStart || getPosition(head) != 0 || getDecoratedTop(head) < getPaddingTop()) return;
        fromStart = true;
        // 固定尺寸网格可能只消费变更通知，静止时也要主动安排下一帧布局。
        requestLayout();
    }

    @Override public void onScrollStateChanged(int state) {
        super.onScrollStateChanged(state);
        // 从中间向上补行时，首项可能在滚动过程中才进入屏幕。
        if (state == RecyclerView.SCROLL_STATE_IDLE && hasStartGap(getItemCount())) {
            fromStart = true;
            requestSimpleAnimationsInNextLayout();
            requestLayout();
        }
    }

    @Override public void scrollToPosition(int position) {
        fromStart = position == 0;
        super.scrollToPosition(position);
    }

    @Override public void scrollToPositionWithOffset(int position, int offset) {
        fromStart = position == 0 && offset == 0;
        super.scrollToPositionWithOffset(position, offset);
    }

    @Override public void onLayoutChildren(RecyclerView.Recycler recycler, RecyclerView.State state) {
        // 预布局保留旧坐标供增删动画使用，最终布局才重算各列。
        if (state.isPreLayout()) {
            super.onLayoutChildren(recycler, state);
            return;
        }
        boolean reset = fromStart && state.getItemCount() > 0;
        fromStart = false;
        if (reset) resetStart(recycler);
        super.onLayoutChildren(recycler, state);
        // 旧位置恢复或末尾删除也可能让首项回到屏内。在提交动画终点前纠正列首空洞。
        if (!reset && hasStartGap(state.getItemCount())) {
            resetStart(recycler);
            super.onLayoutChildren(recycler, state);
        }
    }

    private boolean hasStartGap(int count) {
        int columns = Math.min(getSpanCount(), count);
        if (columns < 2 || getChildCount() < columns || getPosition(getChildAt(0)) != 0) return false;
        boolean gap = false;
        for (int i = 0; i < columns; i++) {
            View child = getChildAt(i);
            if (getPosition(child) != i || getDecoratedTop(child) < getPaddingTop()) return false;
            gap |= getDecoratedTop(child) > getPaddingTop();
        }
        return gap;
    }

    private void resetStart(RecyclerView.Recycler recycler) {
        // 只清分列索引仍会沿用每列的旧起点。暂存卡片并同步清空列引用，保留可复用的视图。
        detachAndScrapAttachedViews(recycler);
        super.onAdapterChanged(null, null);
        super.scrollToPositionWithOffset(0, 0);
    }
}
