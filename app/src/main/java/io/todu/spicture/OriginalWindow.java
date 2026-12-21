package io.todu.spicture;

import java.io.File;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.Set;

/** 仅管理本次查看下载的原图，不接管已有缓存和外部分享文件。 */
final class OriginalWindow {
    private final Viewer viewer;
    private final Gallery gallery;
    private final Set<Media> owned = new HashSet<>();
    private final IdentityHashMap<Media, Runnable> cancellations = new IdentityHashMap<>();
    private Media before, current, after;
    private boolean started;

    OriginalWindow(Viewer viewer, Gallery gallery) {
        this.viewer = viewer;
        this.gallery = gallery;
    }

    // 当前页先订阅下载，再撤销旧预取，翻页时正在传输的原图就能继续使用。
    void focus(int index) {
        before = photo(index - 1);
        current = photo(index);
        after = photo(index + 1);
        // 当前页已完成订阅，尚未开始显示时不保留前一页的低优先级下载。
        pauseAhead();
        releaseUnused();
        if (current != null && current.uri == null) owned.add(current);
    }

    private Media photo(int index) {
        if (index < 0 || index >= gallery.photos.size()) return null;
        Media item = gallery.photos.get(index);
        return item.remote != null && !item.video() ? item : null;
    }

    void ready() {
        if (started || !gallery.foreground() || gallery.viewer != viewer || viewer.m.video()) return;
        started = true;
        fetch(after);
        fetch(before);
    }

    private void fetch(Media item) {
        if (item == null || item.uri != null) return;
        owned.add(item);
        // 预取失败保持缩略图，用户翻到该页时按正常流程重试。
        if (!cancellations.containsKey(item))
            cancellations.put(item, gallery.net.fetch(item, () -> viewer.refreshNeighbor(item),
                    () -> cancellations.remove(item), true));
    }

    void pauseAhead() {
        started = false;
        for (Runnable cancel : cancellations.values()) cancel.run();
        cancellations.clear();
    }

    void keepShared(Media item) {
        owned.remove(item);
    }

    void clear() {
        pauseAhead();
        before = current = after = null;
        releaseUnused();
    }

    private void releaseUnused() {
        var iterator = owned.iterator();
        while (iterator.hasNext()) {
            Media item = iterator.next();
            if (item == before || item == current || item == after) continue;
            iterator.remove();
            File file = RemoteActions.localFile(gallery, item);
            if (file == null) continue;
            item.uri = null;
            gallery.io.execute(() -> DownloadCache.discard(gallery, file));
        }
    }
}
