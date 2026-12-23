package io.todu.spicture;

import android.graphics.drawable.BitmapDrawable;

import java.util.concurrent.Future;

/** 高清图只在当前页使用，缩回或翻页前恢复适屏图，避免进入邻页缓存。 */
final class ZoomPhoto {
    private final Viewer viewer;
    private final Runnable refresh = this::load;
    private Future<?> task;
    private BitmapDrawable preview, detail;
    private int generation;
    private float zoom;
    private boolean pending, moved;

    ZoomPhoto(Viewer viewer) {
        this.viewer = viewer;
    }

    void update(float scale) {
        boolean restored = zoom > 1 && scale <= 1;
        zoom = scale;
        var view = viewer.image;
        if (view == null || viewer.m == null || viewer.m.video()) return;
        if (restored) clear();
        if (!(view.getDrawable() instanceof BitmapDrawable frame)) return;
        if (!needsMore(frame)) {
            if (task != null) moved = true;
            if (pending) viewer.mediaLayer.removeCallbacks(refresh);
            pending = false;
            return;
        }
        // 连续缩放和滑动只在停稳后解码，原生解码未返回时不并发读取同一张图。
        if (task != null) {
            moved = true;
            return;
        }
        if (pending) viewer.mediaLayer.removeCallbacks(refresh);
        pending = true;
        viewer.mediaLayer.postDelayed(refresh, 100);
    }

    // 折叠屏展开或横竖屏切换后，即使倍率为 1，原来的适屏图也可能不够大。
    private boolean needsMore(BitmapDrawable frame) {
        var bitmap = frame.getBitmap();
        int edge = Math.max(bitmap.getWidth(), bitmap.getHeight());
        int source = viewer.m.sourceEdge;
        if (source > 0 && source <= edge) return false;
        return displayScale(frame) * edge > edge + 1;
    }

    private float displayScale(BitmapDrawable frame) {
        var bitmap = frame.getBitmap();
        return zoom * Math.min((float) viewer.mediaLayer.getWidth() / bitmap.getWidth(),
                (float) viewer.mediaLayer.getHeight() / bitmap.getHeight());
    }

    private void load() {
        pending = false;
        var g = viewer.g;
        var item = viewer.m;
        var view = viewer.image;
        if (item == null || !g.foreground() || g.viewer != viewer || viewer.editor != null || viewer.animatedPhoto()
                || item.uri == null || view == null || !(view.getDrawable() instanceof BitmapDrawable frame)
                || !needsMore(frame)) return;
        boolean regional = "image/png".equals(item.mime) || "image/jpeg".equals(item.mime)
                || "image/webp".equals(item.mime);
        if (!regional && !"image/bmp".equals(item.mime) && !"image/heic".equals(item.mime)
                && !"image/heif".equals(item.mime) && !"image/avif".equals(item.mime)) return;

        request(frame, regional);
    }

    private void request(BitmapDrawable frame, boolean regional) {
        var g = viewer.g;
        var item = viewer.m;
        var view = viewer.image;
        var bitmap = frame.getBitmap();
        int edge = Math.max(bitmap.getWidth(), bitmap.getHeight());
        float scale = displayScale(frame);
        float width = bitmap.getWidth() * scale, height = bitmap.getHeight() * scale;
        var visible = ZoomRegion.visible(viewer, width, height);
        int source = item.sourceEdge;
        float ratio = source > 0 ? Math.min(1, source / Math.max(width, height)) : 1;
        if (frame instanceof ZoomRegion region && region.covers(visible, width * ratio, height * ratio)) return;
        long pixels = PhotoBudget.zoomPixels();
        if (pixels < 256 * 1024) return;
        boolean hdr = PhotoHdr.hasHdr(frame);
        boolean wide = bitmap.getColorSpace() != null && bitmap.getColorSpace().isWideGamut();
        long tilePixels = wide ? pixels / 2 : pixels;
        boolean crop = regional && !hdr && (Math.max(width, height) * ratio > 8192
                || width * height * ratio * ratio > tilePixels);
        if (!crop && tilePixels <= (long) bitmap.getWidth() * bitmap.getHeight()) return;
        if (!crop && edge >= 8192) return;

        var uri = item.uri;
        int request = ++generation;
        // 展开窗口只需补到适屏尺寸，主动放大才保留更大的整图。
        int limit = zoom > 1 ? 8192 : Math.min(8192, (int) Math.ceil(Math.max(width, height)));
        task = g.io.submit(() -> {
            BitmapDrawable result = crop ? ZoomRegion.read(g, uri, bitmap, visible, tilePixels) : null;
            if (result == null && (!crop || !(frame instanceof ZoomRegion))
                    && MediaLoad.decode(g, item, uri, limit, limit, pixels) instanceof BitmapDrawable still
                    && PhotoHdr.hasHdr(still) == hdr
                    && Math.max(still.getBitmap().getWidth(), still.getBitmap().getHeight()) > edge)
                result = still;
            var decoded = result;
            g.runOnUiThread(() -> {
                if (generation != request) return;
                task = null;
                boolean retry = moved;
                moved = false;
                if (g.isDestroyed() || g.viewer != viewer || viewer.image != view || viewer.m != item
                        || !uri.equals(item.uri) || viewer.animatedPhoto() || view.getDrawable() != frame) return;
                if (decoded != null && !(retry && decoded instanceof ZoomRegion)) {
                    if (preview == null) preview = frame;
                    detail = decoded;
                    view.setImageDrawable(decoded);
                }
                if (retry || (decoded != null && !(decoded instanceof ZoomRegion) && source <= 0))
                    update(zoom);
            });
        });
    }

    void clear() {
        if (pending) viewer.mediaLayer.removeCallbacks(refresh);
        pending = moved = false;
        generation++;
        if (task != null) task.cancel(true);
        task = null;
        if (detail != null && viewer.image != null && viewer.image.getDrawable() == detail)
            viewer.image.setImageDrawable(preview);
        preview = detail = null;
    }
}
