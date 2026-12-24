package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.view.View;
import android.widget.TextView;
import androidx.recyclerview.widget.StaggeredGridLayoutManager;

import java.util.*;

/** 已展示的列表只向末尾追加。需要插入、删除或重排时，保留当前位置，等用户选择更新。 */
final class ScanDisplay {
    private final Gallery g;
    private View refresh;
    private TextView retryAction;
    private DirectoryIndex.Snapshot pending;
    private DirectoryScan retry;
    private DirectoryScan active;
    private AlbumOrder fixedOrder;
    boolean foldersLast;

    record Position(boolean last, AlbumOrder order, DirectoryIndex.Snapshot pending) {}

    Position position() {
        return new Position(foldersLast, fixedOrder, pending);
    }

    void restore(Position position) {
        foldersLast = position.last();
        fixedOrder = position.order();
        pending = position.pending();
    }

    // 用户主动选择排序时一并应用已完成的变更。
    void sort() {
        if (pending != null) {
            g.albums.put(g.album, pending.items());
            g.net.folders.children = pending.folders();
            pending = null;
        }
        fixedOrder = null;
        foldersLast = false;
    }

    ScanDisplay(Gallery g) {
        this.g = g;
    }

    void reset() {
        pending = null;
        retry = active = null;
        update();
        fixedOrder = null;
        foldersLast = false;
        refresh = retryAction = null;
    }

    boolean fixed() {
        return fixedOrder != null && fixedOrder == AlbumOrder.current(g, g.album);
    }

    void attach(android.widget.LinearLayout top) {
        refresh = g.button(R.drawable.ic_replay, tr(R.string.ui_check_for_updates), this::options);
        top.addView(refresh, g.dp(48), g.dp(48));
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
        pending = null;
        if (scan.cached != null) {
            var cached = scan.cached;
            scan.cached = null;
            if (!cached.items().isEmpty() || !cached.folders().isEmpty()) {
                g.albums.put(scan.key, cached.items());
                g.net.folders.children = cached.folders();
                g.render();
                fixedOrder = AlbumOrder.current(g, scan.key);
                g.albums.put(scan.key, g.photos);
            }
        }
        update();
    }

    private void update() {
        if (refresh == null) return;
        // 有失败目录时优先显示重试数量，避免两个入口同时占用标题空间。
        refresh.setVisibility(retry == null && pending != null ? View.VISIBLE : View.GONE);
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
        } else if (pending != null) apply();
    }

    // 覆盖已展示、正在扫描和等待应用的目录项，避免稍后应用扫描结果时恢复旧名称。
    void renamed(String path, AlbumFolders.Child next) {
        replace(g.net.folders.children, path, next);
        if (pending != null) replace(pending.folders(), path, next);
        var scan = active != null ? active : retry;
        if (scan != null) {
            replace(scan.boundary, path, next);
            if (scan.result != null) replace(scan.result.folders(), path, next);
        }
        if (g.grid.getAdapter() instanceof Tiles tiles) tiles.folderChanged(path, next);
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
        if (scan.additions.isEmpty() || g.viewer != null || g.selection.active) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (!force && now - scan.lastAppend < 350) return;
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
        // 详情关闭后恢复扫描时，未变化的当前目录无需替换整个网格。
        if (!empty && scan.depth == 0 && !scan.changed && !scan.incomplete) {
            update();
            return;
        }
        if (empty || scan.depth == 0) {
            g.albums.put(scan.key, result.items());
            g.net.folders.children = result.folders();
            fixedOrder = null;
            foldersLast = false;
            scan.additions.clear();
            g.render();
        } else {
            append(scan, true);
            // 首次发现的边界目录放在末尾，绝不挤走已经展示的照片。
            if (g.net.folders.children.isEmpty() && !result.folders().isEmpty()) {
                foldersLast = true;
                g.net.folders.children = new ArrayList<>(result.folders());
                ((Tiles) g.grid.getAdapter()).appendFolders();
            }
            if (!scan.incomplete && (foldersLast || scan.changed && (!result.items().equals(g.photos)
                    || !result.folders().equals(g.net.folders.children)))) pending = result;
        }
        update();
    }

    // 显式应用新排序时，用仍可见的同一张照片和顶部偏移恢复浏览位置。
    private void apply() {
        Media anchor = null;
        int offset = 0;
        if (g.grid.getAdapter() instanceof Tiles tiles) {
            for (int i = 0; i < g.grid.getChildCount(); i++) {
                var view = g.grid.getChildAt(i);
                int row = g.grid.getChildAdapterPosition(view);
                if (row < 0 || view.getBottom() <= 0) continue;
                int index = tiles.rows.get(row).index();
                if (index < 0) continue;
                anchor = g.photos.get(index);
                offset = view.getTop();
                break;
            }
        }
        g.albums.put(g.album, pending.items());
        g.net.folders.children = pending.folders();
        reset();
        g.renderFolder(null);
        if (anchor == null) return;
        for (int i = 0; i < g.photos.size(); i++) {
            if (!anchor.remote.equals(g.photos.get(i).remote)) continue;
            var manager = (StaggeredGridLayoutManager) g.grid.getLayoutManager();
            manager.scrollToPositionWithOffset(g.net.folders.children.size() + i, offset);
            break;
        }
    }
}
