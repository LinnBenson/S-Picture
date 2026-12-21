package io.todu.spicture;

import android.widget.ImageView;
import com.bumptech.glide.Glide;
import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.Set;

/** 按相册位置维护预加载范围，只有本次查看下载的原图随窗口移出而删除。 */
final class OriginalWindow {
    private final Viewer viewer;
    private final Gallery gallery;
    private final Set<Media> owned = new HashSet<>();
    private final IdentityHashMap<Media, Runnable> cancellations = new IdentityHashMap<>();
    static final String PREFERENCE = "photoPreloadDistance";
    static final int MAX_DISTANCE = 5;
    private final int distance;
    private final ArrayList<Media> neighbors = new ArrayList<>();
    private final IdentityHashMap<Media, File> held = new IdentityHashMap<>();
    private final IdentityHashMap<Media, ImageView> previews = new IdentityHashMap<>();
    private final ArrayDeque<Media> local = new ArrayDeque<>();
    private ImageView decoding;
    private Media current;
    private boolean started;
    private final Runnable start = this::startAhead;

    static int distance(Gallery g) {
        return Math.max(1, Math.min(MAX_DISTANCE, g.prefs.getInt(PREFERENCE, 1)));
    }

    OriginalWindow(Viewer viewer, Gallery gallery) {
        this.viewer = viewer;
        this.gallery = gallery;
        distance = distance(gallery);
    }

    // 当前页先订阅下载，再撤销旧预取，翻页时正在传输的原图就能继续使用。
    void focus(int index) {
        pauseAhead();
        current = gallery.photos.get(index);
        neighbors.clear();
        // 按距离由近到远，视频占一个位置，不向窗口外补齐。
        for (int step = 1; step <= distance; step++) {
            include(index + step);
            include(index - step);
        }
        previews.entrySet().removeIf(entry -> {
            if (neighbors.contains(entry.getKey())) return false;
            Glide.with(gallery).clear(entry.getValue());
            return true;
        });
        held.entrySet().removeIf(entry -> {
            if (neighbors.contains(entry.getKey())) return false;
            DownloadCache.release(gallery, entry.getValue());
            return true;
        });
        releaseUnused();
        if (!current.video() && current.remote != null && current.uri == null) owned.add(current);
    }

    private void include(int index) {
        if (index < 0 || index >= gallery.photos.size()) return;
        Media item = gallery.photos.get(index);
        if (!item.video() && !item.removed) neighbors.add(item);
    }

    void ready() {
        if (started || !gallery.foreground() || gallery.viewer != viewer || viewer.m.video()) return;
        started = true;
        // 快速翻页时，先让当前图完成显示，再占用下载和解码队列。
        gallery.root.postDelayed(start, 120);
    }

    private void startAhead() {
        if (!started || !gallery.foreground() || gallery.viewer != viewer || current != viewer.m) return;
        for (Media item : neighbors) {
            if (item.removed) continue;
            if (item.remote != null) fetch(item);
            else if (item.uri != null && item != adjacent(-1) && item != adjacent(1)
                    && !previews.containsKey(item)) local.add(item);
        }
        decodeNext();
    }

    private Media adjacent(int step) {
        int index = viewer.index + step;
        return index >= 0 && index < gallery.photos.size() ? gallery.photos.get(index) : null;
    }

    // 同时只解码一张远端位置的本地照片。已撤销任务的回调不能推进新窗口。
    private void decodeNext() {
        Media item = local.poll();
        if (item == null) return;
        ImageView view = decoding = new ImageView(gallery);
        MediaLoad.preloadPhoto(gallery, item, view, () -> {
            if (decoding != view) return;
            decoding = null;
            if (view.getDrawable() != null) previews.put(item, view);
            else Glide.with(gallery).clear(view);
            decodeNext();
        });
    }

    ImageView takePreview(Media item) {
        ImageView view = previews.remove(item);
        if (view != null) view.setTag(this);
        return view;
    }

    private void fetch(Media item) {
        if (held.containsKey(item)) return;
        File cached = DownloadCache.acquire(gallery, item);
        if (cached != null) {
            held.put(item, cached);
            return;
        }
        owned.add(item);
        cancellations.put(item, gallery.net.fetch(item, () -> {
            cancellations.remove(item);
            File file = DownloadCache.acquire(gallery, item);
            if (file != null) held.put(item, file);
            viewer.refreshNeighbor(item);
        }, () -> cancellations.remove(item), true));
    }

    void pauseAhead() {
        started = false;
        gallery.root.removeCallbacks(start);
        local.clear();
        if (decoding != null && !gallery.isDestroyed()) Glide.with(gallery).clear(decoding);
        decoding = null;
        for (Runnable cancel : cancellations.values()) cancel.run();
        cancellations.clear();
    }

    void keepShared(Media item) {
        owned.remove(item);
    }

    void clear() {
        pauseAhead();
        current = null;
        neighbors.clear();
        if (!gallery.isDestroyed())
            for (ImageView view : previews.values()) Glide.with(gallery).clear(view);
        previews.clear();
        for (File file : held.values()) DownloadCache.release(gallery, file);
        held.clear();
        releaseUnused();
    }

    private void releaseUnused() {
        var iterator = owned.iterator();
        while (iterator.hasNext()) {
            Media item = iterator.next();
            if (item == current || neighbors.contains(item)) continue;
            iterator.remove();
            File file = RemoteActions.localFile(gallery, item);
            if (file == null) continue;
            item.uri = null;
            gallery.io.execute(() -> DownloadCache.discard(gallery, file));
        }
    }
}
