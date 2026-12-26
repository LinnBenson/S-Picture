package io.todu.spicture;

import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.request.FutureTarget;

import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.*;

/** Glide 资源按预算保留，系统解码的 HDR 位图只记录弱引用。 */
final class RecentPhotos {
    private final Gallery gallery;
    private final Pins photos = new Pins(8, 8L << 20, 24);
    private final Pins tiles = new Pins(24, 3L << 20, 64);
    private int width, height;
    private final Semaphore writes = new Semaphore(2);

    private final Map<String, HdrFrame> hdrFrames = new LinkedHashMap<>(4, .75f, true);

    private record HdrFrame(int width, int height, WeakReference<Bitmap> image,
            WeakReference<Bitmap> base) {}

    // 只复用相同文件版本、相同窗口尺寸的系统解码结果，不延长大图的生命周期。
    void rememberHdr(Media item, int w, int h, Drawable drawable, Bitmap base) {
        if (item.privatePreview() || item.trash || item.remote != null || !PhotoHdr.hasHdr(drawable)) return;
        Bitmap image = ((BitmapDrawable) drawable).getBitmap();
        hdrFrames.put(item.contentKey(), new HdrFrame(w, h, new WeakReference<>(image),
                new WeakReference<>(base)));
        if (hdrFrames.size() > 3) hdrFrames.remove(hdrFrames.keySet().iterator().next());
    }

    record HdrImage(Bitmap image, Bitmap base) {}

    HdrImage hdrImage(Media item, int w, int h) {
        if (hdrFrames.isEmpty() || item.removed || item.privatePreview() || item.trash || item.remote != null)
            return null;
        var frame = hdrFrames.get(item.contentKey());
        if (frame == null || frame.width != w || frame.height != h) return null;
        Bitmap image = frame.image.get(), base = frame.base.get();
        if (image == null || image.isRecycled() || android.os.Build.VERSION.SDK_INT == 34
                && (base == null || base.isRecycled())) return null;
        return new HdrImage(image, base);
    }

    private record Held(FutureTarget<?> target, int bytes, boolean source) {}

    private final class Pins {
        final int count;
        final long budget;
        final Map<String, Held> items = new LinkedHashMap<>(16, .75f, true);
        long used;

        Pins(int count, long limit, int fraction) {
            this.count = count;
            budget = Math.min(limit, Runtime.getRuntime().maxMemory() / fraction);
        }

        boolean source(String key) {
            var held = items.get(key);
            return held != null && held.source;
        }

        void hold(String key, int bytes, boolean source, RequestBuilder<?> request, int w, int h) {
            if (bytes > budget || items.get(key) != null) return;
            var future = request.clone().listener(null).onlyRetrieveFromCache(true).submit(w, h);
            // 内存命中同步完成，不排队等待，也不触发第二次解码。
            if (!future.isDone()) {
                Glide.with(gallery).clear(future);
                return;
            }
            while (used + bytes > budget || items.size() >= count) {
                var old = items.remove(items.keySet().iterator().next());
                Glide.with(gallery).clear(old.target);
                used -= old.bytes;
            }
            items.put(key, new Held(future, bytes, source));
            used += bytes;
        }

        void clear() {
            for (var held : items.values()) Glide.with(gallery).clear(held.target);
            items.clear();
            used = 0;
        }
    }

    RecentPhotos(Gallery gallery) {
        this.gallery = gallery;
    }

    boolean source(Media m) {
        return photos.source(m.contentKey());
    }

    boolean tile(String name) {
        return tiles.source(name);
    }

    void keepTile(String name, RequestBuilder<Bitmap> request, Drawable drawable, int edge) {
        if (drawable instanceof android.graphics.drawable.TransitionDrawable fade)
            drawable = fade.getDrawable(fade.getNumberOfLayers() - 1);
        if (drawable instanceof BitmapDrawable bitmap)
            tiles.hold(
                    name, bitmap.getBitmap().getAllocationByteCount(), true, request, edge, edge);
    }

    void retain(Media item, int w, int h, Drawable drawable) {
        if (item.privatePreview() || item.removed || item.trash
                || item.remote != null
                || !item.mime.equals("image/jpeg")
                || w <= 0
                || h <= 0
                || !(drawable instanceof BitmapDrawable image)) return;
        if (width != w || height != h) photos.clear();
        width = w;
        height = h;
        var bitmap = image.getBitmap();
        String name = ThumbnailStore.displayKey(item, w, h);
        boolean source = gallery.thumbnails.find(name, item) == null;
        var request = MediaLoad.full(gallery, item);
        photos.hold(item.contentKey(), bitmap.getAllocationByteCount(), source, request, w, h);
        // 仅持久化原图按窗口尺寸解码出的标准色域像素，宽色域和 HDR 保持原解码路径。
        if (!source
                || (long) w * h > 2600000L
                || bitmap.getConfig() != Bitmap.Config.ARGB_8888
                || bitmap.getColorSpace() == null
                || !bitmap.getColorSpace().isSrgb()
                || (android.os.Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap())
                || !writes.tryAcquire()) return;
        var writer = gallery.thumbnails.writer(item, name);
        gallery.io.execute(
                () -> {
                    // 使用独立请求持有位图至写完，避免离页回收时读到复用后的内容。
                    var future =
                            Glide.with(gallery.getApplicationContext())
                                    .load(item.uri)
                                    .signature(
                                            new com.bumptech.glide.signature.ObjectKey(
                                                    item.contentKey()))
                                    .diskCacheStrategy(
                                            com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                                    .centerInside()
                                    .disallowHardwareConfig()
                                    .onlyRetrieveFromCache(true)
                                    .submit(w, h);
                    try {
                        if (future.get() instanceof BitmapDrawable result
                                && result.getBitmap() == bitmap) writer.saveDisplay(bitmap);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException | CancellationException missed) {
                        // 资源已回收就放弃写入，不再次解码。
                    } finally {
                        Glide.with(gallery.getApplicationContext()).clear(future);
                        writes.release();
                    }
                });
    }

    void clear() {
        hdrFrames.clear();
        photos.clear();
        tiles.clear();
    }
}
