package io.todu.spicture;

import android.view.View;

import androidx.recyclerview.widget.*;

import java.util.*;

/** 以相册标识保存可见行。收藏入口增减或折叠屏列数变化时，原下标可能已经失效。 */
final class AlbumAnchor {
    private final Map<String, Integer> offsets = new LinkedHashMap<>();
    private Map<android.net.Uri, Float> coverSizes = Map.of();
    private int previous, columns, width;
    private android.os.Parcelable layoutState;
    private List<Tiles.Item> savedRows = List.of();

    void remember(RecyclerView grid) {
        if (grid == null
                || !(grid.getAdapter() instanceof Tiles tiles)
                || !tiles.albums
                || grid.getChildCount() == 0) return;
        offsets.clear();
        // 返回相同列表时恢复每列的偏移，单个锚点无法还原交错的列首高度。
        layoutState = grid.getLayoutManager().onSaveInstanceState();
        columns = tiles.columns;
        width = tiles.windowWidth;
        savedRows = new ArrayList<>(tiles.rows);
        // 顶部也要保留分列；只有列表变化时才让新入口从顶部展示。
        boolean atTop = !grid.canScrollVertically(-1);
        coverSizes = new HashMap<>();
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            int index = grid.getChildAdapterPosition(child);
            if (index < 0 || child.getBottom() <= 0) continue;
            var holder = (Tiles.Holder) grid.getChildViewHolder(child);
            holder.image.rememberCover(coverSizes);
            if (atTop) continue;
            if (offsets.isEmpty()) previous = index;
            offsets.put(tiles.rows.get(index).key(), child.getTop() - grid.getPaddingTop());
        }
    }

    void restore(RecyclerView grid, Tiles tiles) {
        if (tiles.rows.isEmpty()) return;
        StaggeredGridLayoutManager layout = (StaggeredGridLayoutManager) grid.getLayoutManager();
        if (layoutState != null && columns == tiles.columns && width == tiles.windowWidth
                && savedRows.equals(tiles.rows)) {
            tiles.restoredCovers = coverSizes;
            layout.onRestoreInstanceState(layoutState);
            return;
        }
        if (offsets.isEmpty()) return;
        for (var entry : offsets.entrySet()) {
            for (int i = 0; i < tiles.rows.size(); i++) {
                if (tiles.rows.get(i).key().equals(entry.getKey())) {
                    layout.scrollToPositionWithOffset(i, entry.getValue());
                    return;
                }
            }
        }
        layout.scrollToPositionWithOffset(Math.min(previous, tiles.rows.size() - 1), 0);
    }
}
