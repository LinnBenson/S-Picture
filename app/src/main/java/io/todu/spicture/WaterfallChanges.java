package io.todu.spicture;

import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListUpdateCallback;

import java.util.ArrayList;
import java.util.List;

/** 跳过未变的首尾，只比较实际变化的区间。大范围重排交给原有的位置恢复和过渡动画。 */
final class WaterfallChanges extends DiffUtil.Callback implements ListUpdateCallback {
    private final Tiles tiles;
    private final List<Media> before, after;
    private final int offset;

    private WaterfallChanges(Tiles tiles, List<Media> before, List<Media> after, int offset) {
        this.tiles = tiles;
        this.before = before;
        this.after = after;
        this.offset = offset;
    }

    static boolean apply(Tiles tiles, MediaRows rows, List<Media> next) {
        var old = tiles.g.photos;
        int start = 0, end = old.size(), limit = next.size();
        while (start < Math.min(end, limit) && old.get(start) == next.get(start)) start++;
        if (start == end && start == limit) return true;
        while (end > start && limit > start && old.get(end - 1) == next.get(limit - 1)) {
            end--;
            limit--;
        }
        int removed = end - start, added = limit - start;
        var change = new WaterfallChanges(tiles, old.subList(start, end), next.subList(start, limit), start);
        DiffUtil.DiffResult diff = null;
        // 连续增删只发一条通知。混合更新限制比较范围，避免在主线程对整库做移动检测。
        if (removed > 0 && added > 0) {
            if (Math.max(removed, added) > 512) {
                if (removed != added) return change.applyScattered(rows, next);
                change.replaceInPlace();
                return true;
            }
            // 分发移动及内容变化时仍可能回查旧行，不能沿用即将失效的子列表。
            change = new WaterfallChanges(tiles, new ArrayList<>(change.before), change.after, start);
            diff = DiffUtil.calculateDiff(change, Math.max(removed, added) <= 128);
        }
        // 滚动索引持有原列表引用，在发出任何通知之前一次性提交新内容。
        if (removed == added) {
            for (int i = start; i < limit; i++) old.set(i, next.get(i));
        } else {
            old.subList(start, end).clear();
            old.addAll(start, next.subList(start, limit));
            rows.resize(next.size());
        }
        if (diff != null) diff.dispatchUpdatesTo(change);
        else if (added > 0) change.onInserted(0, added);
        else change.onRemoved(0, removed);
        return true;
    }

    // 跨越很多行的纯增删可按原顺序线性核对，不对整个相册执行差异搜索。
    private boolean applyScattered(MediaRows rows, List<Media> next) {
        boolean inserting = after.size() > before.size();
        var longer = inserting ? after : before;
        var shorter = inserting ? before : after;
        int[] runs = new int[128];
        int used = 0, match = 0, excess = longer.size() - shorter.size();
        for (int i = 0; i < longer.size();) {
            int start = i;
            while (i < longer.size() && (match == shorter.size() || longer.get(i) != shorter.get(match))) {
                if (++i - match > excess) return false;
            }
            if (i > start) {
                // 过多零散通知可能阻塞下一帧，改用已有的整体过渡。
                if (used == runs.length) return false;
                runs[used++] = start;
                runs[used++] = i - start;
            }
            if (i < longer.size()) {
                match++;
                i++;
            }
        }
        if (match != shorter.size()) return false;
        var old = tiles.g.photos;
        old.clear();
        old.addAll(next);
        rows.resize(next.size());
        // 新位置从前往后插入，旧位置从后往前移除，避免下标偏移。
        for (int i = 0; i < used; i += 2) {
            if (inserting) onInserted(runs[i], runs[i + 1]);
            else onRemoved(runs[used - 2 - i], runs[used - 1 - i]);
        }
        return true;
    }

    // 大量分散的元数据变化只重绑有变化的连续区段。
    private void replaceInPlace() {
        int i = 0;
        while (i < before.size()) {
            int start = i;
            while (i < before.size() && before.get(i) != after.get(i)) {
                before.set(i, after.get(i));
                i++;
            }
            if (i > start) onChanged(start, i - start, null);
            i++;
        }
    }

    @Override public int getOldListSize() { return before.size(); }
    @Override public int getNewListSize() { return after.size(); }

    @Override
    public boolean areItemsTheSame(int a, int b) {
        Media left = before.get(a), right = after.get(b);
        return left == right || left.uri != null && left.uri.equals(right.uri);
    }

    @Override
    public boolean areContentsTheSame(int a, int b) {
        return before.get(a) == after.get(b);
    }

    @Override public void onInserted(int position, int count) {
        tiles.notifyItemRangeInserted(offset + position, count);
    }

    @Override public void onRemoved(int position, int count) {
        tiles.notifyItemRangeRemoved(offset + position, count);
    }

    @Override public void onMoved(int from, int to) {
        tiles.notifyItemMoved(offset + from, offset + to);
    }

    @Override public void onChanged(int position, int count, Object payload) {
        tiles.notifyItemRangeChanged(offset + position, count, payload);
    }
}
