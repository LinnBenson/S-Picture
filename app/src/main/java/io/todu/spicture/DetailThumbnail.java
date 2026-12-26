package io.todu.spicture;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;

/** 仅为当前已展示的媒体补图，不重新下载原片或启动第二个解码器。 */
final class DetailThumbnail {
    // 从详情补图时沿用网格的生成尺寸，避免返回后复用过小的视频帧。
    private static int edge(Gallery g, Media item) {
        // 所有本机网格尺寸都能复用 512 像素的缓存。
        if (item.remote == null) return 512;
        var grid = g.grid;
        if (grid == null || !(grid.getAdapter() instanceof Tiles tiles) || grid.getWidth() <= 0)
            return 1024;
        int width = (grid.getWidth() - grid.getPaddingLeft() - grid.getPaddingRight()) / tiles.columns;
        return Tiles.remoteEdge(item, Math.max(1, width - g.dp(6)), 0);
    }

    private static boolean missing(Gallery g, Media item) {
        if (item.removed || item.privatePreview() || item.trash || g.isDestroyed()) return false;
        if (item.remote == null && !item.video() && !MediaFormats.specialImage(item.mime)) return false;
        return !g.thumbnails.hasPreview(item);
    }

    // 只复制缩小后的像素，避免离页后后台线程继续引用 Glide 已回收的资源。
    static void photo(Gallery g, Media item, Drawable drawable) {
        if (drawable == null || !missing(g, item)) return;
        int width = drawable.getIntrinsicWidth(), height = drawable.getIntrinsicHeight();
        if (width <= 0 || height <= 0) return;
        Rect old = drawable.copyBounds();
        try {
            int edge = edge(g, item);
            Bitmap frame = target(width, height, edge);
            drawable.setBounds(0, 0, frame.getWidth(), frame.getHeight());
            drawPhoto(drawable, frame, item.remote != null);
            save(g, item, frame, edge);
        } catch (RuntimeException unavailable) {
            // 不能在软件画布绘制的资源交回列表按原流程生成。
        } finally {
            drawable.setBounds(old);
        }
    }

    private static void drawPhoto(Drawable drawable, Bitmap frame, boolean remote) {
        drawable.draw(new Canvas(frame));
        // ARGB 画布默认带透明通道。仅在原位图确定不透明且铺满画布时沿用其标记。
        if (remote && drawable instanceof BitmapDrawable photo && photo.getBitmap() != null
                && !photo.getBitmap().hasAlpha() && photo.getAlpha() == 255
                && photo.getGravity() == android.view.Gravity.FILL && photo.getColorFilter() == null)
            frame.setHasAlpha(false);
    }

    static void video(Gallery g, Media item, View view) {
        if (!missing(g, item) || view.getWidth() <= 0 || view.getHeight() <= 0) return;
        try {
            int edge = edge(g, item);
            Bitmap frame = target(view.getWidth(), view.getHeight(), edge);
            if (view instanceof TextureView texture && texture.isAvailable()) {
                if (texture.getBitmap(frame) != null) save(g, item, frame, edge);
            } else if (view instanceof SurfaceView surface) {
                long revision = CacheCleanup.revision();
                PixelCopy.request(surface, frame, status -> {
                    if (status == PixelCopy.SUCCESS && CacheCleanup.current(revision) && missing(g, item))
                        save(g, item, frame, edge);
                }, view.getHandler());
            }
        } catch (RuntimeException unavailable) {
            // 快速翻页或切换窗口时表面可能已经销毁。
        }
    }

    private static Bitmap target(int width, int height, int edge) {
        float scale = Math.min(1f, (float) edge / Math.max(width, height));
        return Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
    }

    private static void save(Gallery g, Media item, Bitmap frame, int edge) {
        item.previewFailed = false;
        item.previewRatio = (float) frame.getHeight() / frame.getWidth();
        if (item.remote != null) g.net.previews.remember(item, frame);
        // 网络详情补图也要随目录清理失效，避免退出详情后旧任务回写。
        String name = MediaLoad.name(item, edge);
        var writer = item.remote == null ? g.thumbnails.writer(item, name)
                : g.thumbnails.previewWriter(item, name);
        g.io.execute(() -> {
            if (MediaLoad.previewFile(g, item) != null) return;
            writer.savePreview(frame, () -> Thread.currentThread().isInterrupted());
            if (item.remote != null && item.autoCoverAlbum != null) NetworkCover.usePreview(g, item);
        });
    }
}
