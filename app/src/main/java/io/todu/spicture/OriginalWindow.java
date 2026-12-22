package io.todu.spicture;

import android.widget.ImageView;
import com.bumptech.glide.Glide;
import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.Set;

/** 按相册位置维护预加载范围，翻页只取消离开窗口的任务。 */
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
    private int lastIndex = -1, direction = 1;
    private long lastTurn, delay;
    private boolean turned;
    private final ArrayDeque<Media> remote = new ArrayDeque<>();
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
        stopScheduling();
        long now = android.os.SystemClock.uptimeMillis();
        int delta = index - lastIndex;
        boolean adjacent = lastIndex >= 0 && Math.abs(delta) == 1;
        boolean continuing = turned && adjacent && delta == direction && now - lastTurn < 2500;
        turned = adjacent;
        if (lastIndex >= 0 && delta != 0) direction = Integer.signum(delta);
        delay = lastIndex >= 0 && now - lastTurn < 280 ? 180 : 40;
        lastIndex = index;
        lastTurn = now;
        current = gallery.photos.get(index);
        neighbors.clear();
        // 连续同向翻页时只调整窗口内的顺序，仍保留反向邻图。
        boolean forward = continuing && current.remote != null && distance >= 2;
        for (int step = 1; step <= distance; step++) {
            include(index + direction * step);
            if (forward && step == 1) continue;
            if (forward && step == 2) include(index - direction);
            include(index - direction * step);
        }
        cancellations.entrySet().removeIf(entry -> {
            if (neighbors.contains(entry.getKey())) return false;
            entry.getValue().run();
            return true;
        });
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
        gallery.root.postDelayed(start, delay);
    }

    private void startAhead() {
        if (!started || !gallery.foreground() || gallery.viewer != viewer || current != viewer.m) return;
        for (Media item : neighbors) {
            if (item.removed) continue;
            if (item.remote != null) {
                if (!held.containsKey(item) && !cancellations.containsKey(item)) remote.add(item);
            } else if (item.uri != null && item != adjacent(-1) && item != adjacent(1)
                    && !previews.containsKey(item)) local.add(item);
        }
        pump();
        decodeNext();
    }

    // 只提交最近的两项。更远的原图留在窗口内排队，反向翻页时可直接重排。
    private void pump() {
        if (!started || viewer.m != current || gallery.viewer != viewer || !gallery.foreground()) return;
        int limit = PhotoBudget.parallelism();
        while (!remote.isEmpty() && cancellations.size() < limit) {
            Media item = remote.removeFirst();
            if (!item.removed && gallery.net.server != null) fetch(item);
        }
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
        if (view != null && !MediaLoad.ready(gallery, item, view)) view.setTag(this);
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
            if (started && neighbors.contains(item)) viewer.refreshNeighbor(item);
            pump();
        }, () -> {
            cancellations.remove(item);
            pump();
        }, true));
    }

    private void stopScheduling() {
        started = false;
        gallery.root.removeCallbacks(start);
        local.clear();
        remote.clear();
        if (decoding != null && !gallery.isDestroyed()) Glide.with(gallery).clear(decoding);
        decoding = null;
    }

    void pauseAhead() {
        stopScheduling();
        for (Runnable cancel : cancellations.values()) cancel.run();
        cancellations.clear();
    }

    // 保留上一页视图本身，Glide 仍持有位图所有权，不复制像素。
    boolean remember(Media item, ImageView view) {
        if (view == null || !MediaLoad.retainable(gallery, item, view)) return false;
        MediaLoad.markReady(gallery, item, view);
        previews.put(item, view);
        return true;
    }

    void trim() {
        pauseAhead();
        if (!gallery.isDestroyed())
            for (ImageView view : previews.values()) Glide.with(gallery).clear(view);
        previews.clear();
    }

    void keepShared(Media item) {
        owned.remove(item);
    }

    void clear() {
        trim();
        current = null;
        neighbors.clear();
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
            if (!DownloadCache.park(item, file)) {
                item.uri = null;
                gallery.io.execute(() -> DownloadCache.discard(gallery, file));
            }
        }
    }
}
