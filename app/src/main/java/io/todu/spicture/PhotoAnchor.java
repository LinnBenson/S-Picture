package io.todu.spicture;

import android.net.Uri;
import android.os.Parcelable;
import android.view.View;

import androidx.recyclerview.widget.*;

import java.util.List;

/** 按可见内容记住各个时间视图的位置。年、月分组的预览数量会随窗口宽度变化。 */
record PhotoAnchor(
        Uri uri,
        int index,
        int position,
        boolean heading,
        boolean atTop,
        int width,
        int height,
        boolean waterfall,
        int columns,
        int count,
        Parcelable state) {
    // 瀑布流滚动范围是估算值。优先看首项外框，忽略卡片内部边距和动画位移。
    static boolean atTop(RecyclerView grid) {
        var manager = grid.getLayoutManager();
        View first = manager == null ? null : manager.findViewByPosition(0);
        if (first == null) return grid.getChildCount() == 0;
        return manager.getDecoratedTop(first) >= grid.getPaddingTop();
    }

    static PhotoAnchor capture(RecyclerView grid, List<Media> photos) {
        if (!(grid.getAdapter() instanceof Tiles tiles) || tiles.albums) return null;
        int first = Integer.MAX_VALUE;
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            int pos = grid.getChildAdapterPosition(child);
            if (pos >= 0
                    && child.getBottom() > grid.getPaddingTop()
                    && child.getTop() < grid.getHeight() - grid.getPaddingBottom())
                first = Math.min(first, pos);
        }
        // 快速连续重排时，中间网格可能还没有完成首帧布局。
        if (first >= tiles.rows.size()) return null;
        var row = tiles.rows.get(first);
        if (row.index() < 0 || row.index() >= photos.size()) return null;
        return new PhotoAnchor(
                photos.get(row.index()).uri,
                row.index(),
                first,
                row.text() != null,
                atTop(grid),
                tiles.windowWidth,
                tiles.windowHeight,
                tiles.water,
                tiles.baseColumns,
                tiles.rows.size(),
                grid.getLayoutManager().onSaveInstanceState());
    }

    void restore(RecyclerView grid, Tiles tiles) {
        if (tiles.rows.isEmpty()) return;
        // 新网格默认从首项开始。停在顶部时不追踪已被新照片挤到后面的旧首项。
        if (atTop && !java.util.Objects.equals(uri, tiles.g.photos.get(0).uri)) return;
        var manager = grid.getLayoutManager();
        int media = locate(tiles.g.photos);
        // 同一布局切回时保留行内偏移及瀑布流各列的相对位置。
        if (state != null
                && width == tiles.windowWidth
                && height == tiles.windowHeight
                && waterfall == tiles.water
                && columns == tiles.columns
                && count == tiles.rows.size()
                && media == index
                && tiles.rows.get(position).index() == index
                && (tiles.rows.get(position).text() != null) == heading) {
            manager.onRestoreInstanceState(state);
            return;
        }
        int target = tiles.water ? media : timelinePosition(tiles.rows, media);
        if (manager instanceof StaggeredGridLayoutManager flow)
            flow.scrollToPositionWithOffset(target, 0);
        else ((GridLayoutManager) manager).scrollToPositionWithOffset(target, 0);
    }

    private int locate(List<Media> photos) {
        if (index < photos.size() && uri.equals(photos.get(index).uri)) return index;
        for (int i = 0; i < photos.size(); i++) if (uri.equals(photos.get(i).uri)) return i;
        return Math.min(index, photos.size() - 1);
    }

    static int firstRow(List<Tiles.Item> rows, int media) {
        // 找到首个下标不小于锚点的条目。标题与组内第一张照片共享下标。
        int lo = 0, hi = rows.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (rows.get(mid).index() < media) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private int timelinePosition(List<Tiles.Item> rows, int media) {
        int lo = firstRow(rows, media);
        if (lo < rows.size() && rows.get(lo).index() == media && !heading)
            return rows.get(lo).text() == null ? lo : lo + 1;
        // 分组首项变动时回到对应的日期标题。
        if (lo == rows.size() || rows.get(lo).index() != media) lo--;
        while (lo > 0 && rows.get(lo).text() == null) lo--;
        return lo;
    }
}
