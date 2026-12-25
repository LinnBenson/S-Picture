package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.view.View;
import android.widget.TextView;
import androidx.recyclerview.widget.StaggeredGridLayoutManager;

import java.util.*;

/** 首轮扫描分批出图，完整排序在列表停稳后应用。 */
final class ScanDisplay {
    private final Gallery g;
    private TextView retryAction;
    private DirectoryScan retry, active;
    private AlbumOrder fixedOrder;
    private boolean scheduled;
    private final Runnable flush = this::flush;

    private void flush() {
        scheduled = false;
        g.net.resumeScan();
    }

    record Position(AlbumOrder order) {}

    Position position() {
        return new Position(fixedOrder);
    }

    void restore(Position position) {
        fixedOrder = position.order();
    }

    void sort() {
        fixedOrder = null;
    }

    ScanDisplay(Gallery g) {
        this.g = g;
    }

    void reset() {
        retry = active = null;
        update();
        fixedOrder = null;
        if (scheduled) g.root.removeCallbacks(flush);
        scheduled = false;
        retryAction = null;
    }

    boolean fixed() {
        return fixedOrder != null && fixedOrder == AlbumOrder.current(g, g.album);
    }

    void attach(android.widget.LinearLayout top) {
        retryAction = g.label("", 13, true);
        retryAction.setTextColor(Screen.BLUE);
        retryAction.setGravity(android.view.Gravity.CENTER);
        g.feedback(retryAction);
        g.taps.bind(retryAction, v -> options());
        top.addView(retryAction, g.dp(64), g.dp(48));
        update();
    }

    void begin(DirectoryScan scan) {
        active = scan;
        retry = null;
        if (scan.cached != null) {
            var cached = scan.cached;
            scan.cached = null;
            if (!cached.items().isEmpty() || !cached.folders().isEmpty()) {
                fixedOrder = AlbumOrder.current(g, scan.key);
                g.albums.put(scan.key, fixedOrder == scan.order ? scan.ordered : fixedOrder.forDisplay(cached.items()));
                scan.ordered = null;
                g.net.folders.children = cached.folders();
                g.render();
                if (!g.search.filtering()) g.albums.put(scan.key, g.photos);
            }
        }
        update();
    }

    private void update() {
        if (retryAction == null) return;
        retryAction.setVisibility(retry == null ? View.GONE : View.VISIBLE);
        if (retry == null) return;
        String label = tr(R.string.ui_retry_prefix) + retry.failed.size();
        if (label.contentEquals(retryAction.getText())) return;
        retryAction.setText(label);
        retryAction.setContentDescription(label);
    }

    private void options() {
        if (retry != null) {
            var scan = retry;
            var labels = new ArrayList<String>();
            labels.add(tr(R.string.ui_retry_all));
            for (String path : scan.failed) labels.add(path.substring(scan.root.length()));
            g.choose(tr(R.string.ui_unreadable_folders), labels.toArray(String[]::new),
                    index -> g.menuDrawable(index == 0 ? R.drawable.ic_replay : R.drawable.ic_folder), i -> {
                if (scan != retry) return;
                scan.retry(i - 1);
                g.net.retry(scan);
            });
        }
    }

    // 覆盖已展示、正在扫描和等待应用的目录项，避免稍后应用扫描结果时恢复旧名称。
    void renamed(String path, AlbumFolders.Child next) {
        replace(g.net.folders.children, path, next);
        var scan = active != null ? active : retry;
        if (scan != null) {
            replace(scan.boundary, path, next);
            if (scan.result != null) replace(scan.result.folders(), path, next);
        }
        if (g.search.filtering()) g.search.refreshed(g.visibleMedia());
        else if (g.grid.getAdapter() instanceof Tiles tiles) tiles.folderChanged(path, next);
    }

    private static void replace(List<AlbumFolders.Child> children, String path, AlbumFolders.Child next) {
        for (int i = 0; i < children.size(); i++) {
            if (!path.equals(children.get(i).path())) continue;
            children.set(i, next);
            AlbumOrder.sortFolders(children);
            return;
        }
    }

    void append(DirectoryScan scan, boolean force) {
        if (g.search.filtering() || scan.additions.isEmpty() || g.viewer != null || g.selection.active) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (!force && (scan.manual || scan.depth == 0 || !scan.previous.isEmpty())) return;
        long wait = scan.lastAppend + 180 - now;
        if (!force && wait > 0) {
            if (!scheduled) g.root.postDelayed(flush, wait);
            scheduled = true;
            return;
        }
        scan.lastAppend = now;
        if (g.photos.isEmpty() && g.net.folders.children.isEmpty()) {
            g.albums.put(scan.key, new ArrayList<>(scan.additions));
            g.render();
        } else {
            int start = g.photos.size();
            g.photos.addAll(scan.additions);
            ((Tiles) g.grid.getAdapter()).appendMedia(start);
        }
        fixedOrder = AlbumOrder.current(g, scan.key);
        g.albums.put(scan.key, g.photos);
        scan.additions.clear();
    }

    void finish(DirectoryScan scan, DirectoryIndex.Snapshot result) {
        active = null;
        retry = scan.incomplete ? scan : null;
        boolean empty = g.photos.isEmpty() && g.net.folders.children.isEmpty();
        update();
        if (g.search.filtering()) {
            if (!scan.changed && !scan.incomplete && !g.albums.getOrDefault(scan.key, List.of()).isEmpty()) return;
            // 结果网格只持有匹配项，目录缓存仍保存全部媒体。
            var full = g.albums.getOrDefault(scan.key, List.of());
            if (scan.incomplete && !scan.previous.isEmpty()) {
                full = new ArrayList<>(full);
                full.addAll(scan.additions);
            } else {
                full = result.items();
                g.net.folders.children = result.folders();
            }
            fixedOrder = AlbumOrder.current(g, scan.key);
            var ordered = fixedOrder == scan.order && !scan.incomplete ? scan.ordered
                    : fixedOrder.forDisplay(full);
            g.albums.put(scan.key, ordered);
            scan.additions.clear();
            g.search.refreshed(ordered);
            return;
        }
        if (!empty && !scan.changed && !scan.incomplete) return;
        // 某个分支失败时保留旧照片，不能把暂时不可读的文件视为已删除。
        if (!empty && scan.incomplete && !scan.previous.isEmpty()) {
            append(scan, true);
            return;
        }
        scan.additions.clear();
        fixedOrder = AlbumOrder.current(g, scan.key);
        var next = fixedOrder == scan.order ? scan.ordered : fixedOrder.forDisplay(result.items());
        scan.ordered = null;
        boolean sameFolders = result.folders().equals(g.net.folders.children);
        if (!empty && sameFolders && next.equals(g.photos)) return;
        apply(next, result.folders(), !empty && !next.isEmpty() && sameFolders);
    }

    // 大幅重排时按路径恢复可见项，停在顶部时则直接展示新照片。
    private void apply(List<Media> next, List<AlbumFolders.Child> folders, boolean incremental) {
        Media anchor = null;
        int offset = 0;
        if (g.grid.getAdapter() instanceof Tiles tiles && !PhotoAnchor.atTop(g.grid)) {
            for (int i = 0; i < g.grid.getChildCount(); i++) {
                var view = g.grid.getChildAt(i);
                int row = g.grid.getChildAdapterPosition(view);
                if (row < 0 || view.getBottom() <= 0) continue;
                int index = tiles.rows.get(row).index();
                if (index < 0) continue;
                anchor = g.photos.get(index);
                offset = view.getTop() - g.grid.getPaddingTop();
                break;
            }
        }
        if (!incremental || !(g.grid.getAdapter() instanceof Tiles tiles) || !tiles.updateWaterfall(next)) {
            g.albums.put(g.album, next);
            g.net.folders.children = folders;
            g.renderFolder(null);
        }
        g.albums.put(g.album, g.photos);
        if (anchor == null) return;
        for (int i = 0; i < g.photos.size(); i++) {
            if (!anchor.remote.equals(g.photos.get(i).remote)) continue;
            var manager = (StaggeredGridLayoutManager) g.grid.getLayoutManager();
            manager.scrollToPositionWithOffset(g.net.folders.children.size() + i, offset);
            break;
        }
    }
}
