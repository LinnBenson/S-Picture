package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.Priority;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.load.resource.bitmap.BitmapTransitionOptions;
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;
import com.bumptech.glide.signature.ObjectKey;

/** 绑定当前视图的加载状态，防止异步回调覆盖已经复用的单元格。 */
final class MediaLoad {
    static final int FADE_MS = 100;
    private Runnable cancel;
    private java.util.function.Consumer<Bitmap> showFirst;
    private java.lang.ref.WeakReference<Bitmap> temporary;

    static boolean pendingFrame(TextView state, ImageView image) {
        return state.getTag() instanceof MediaLoad token && token.temporary != null
                && image.getDrawable() instanceof android.graphics.drawable.BitmapDrawable drawable
                && token.temporary.get() == drawable.getBitmap();
    }

    private void observeFirstFrame(Gallery g, Media item, ImageView image, TextView state) {
        showFirst = bitmap -> g.runOnUiThread(() -> {
            if (g.isDestroyed() || state.getTag() != this || image.getDrawable() != null) return;
            image.setImageBitmap(bitmap);
            temporary = new java.lang.ref.WeakReference<>(bitmap);
        });
        item.firstFrame = new java.lang.ref.WeakReference<>(showFirst);
    }

    static void unbind(TextView state) {
        if (state.getTag() instanceof MediaLoad previous && previous.cancel != null)
            previous.cancel.run();
        state.setTag(null);
    }

    static void bind(
            Gallery g, Media m, ImageView image, TextView state, boolean detail, Runnable ready) {
        bind(g, m, image, state, detail, ready, 256, 0);
    }

    static void bind(
            Gallery g,
            Media m,
            ImageView image,
            TextView state,
            boolean detail,
            Runnable ready,
            int edge, int displayEdge) {
        unbind(state);
        MediaLoad token = new MediaLoad();
        state.setTag(token);
        state.setVisibility(View.GONE);
        if (detail && g.viewer != null) g.viewer.photoLoading(image, true);
        boolean remoteTile = m.remote != null && !detail;
        if (!remoteTile)
            g.taps.bind(state, v -> bind(g, m, image, state, detail, ready, edge, displayEdge));
        Runnable failure =
                () -> {
                    if (state.getTag() != token || g.isDestroyed()) return;
                    token.cancel = null;
                    if (detail && g.viewer != null) g.viewer.photoLoading(image, false);
                    if (remoteTile && m.uri == null) {
                        // 列表点击由卡片处理，详情保留当前图片的重试入口。
                        state.setOnClickListener(null);
                        state.setClickable(false);
                        state.setText(m.name);
                        state.setVisibility(View.VISIBLE);
                        return;
                    }
                    String reason =
                            m.uri == null
                                    ? tr(R.string.ui_download_failed)
                                    : detail
                                            ? tr(R.string.ui_cannot_decode)
                                                    + m.mime.substring(m.mime.indexOf('/') + 1)
                                                            .toUpperCase(java.util.Locale.ROOT)
                                            : tr(R.string.ui_loading_failed);
                    state.setText(tr(R.string.load_retry, reason));
                    state.setVisibility(View.VISIBLE);
                };
        Runnable load =
                () -> {
                    if (state.getTag() != token || g.isDestroyed()) return;
                    token.cancel = null;
                    // 取帧器会顺带解析时长，完成后仍缺失才让列表补读。
                    boolean waitForDuration = !detail && m.video() && m.duration <= 0;
                    if (!waitForDuration) ready.run();
                    if (detail) {
                        if (!m.video() && ready(g, m, image)) {
                            image.post(() -> {
                                if (state.getTag() == token && g.viewer != null) g.viewer.loaded(image);
                            });
                            return;
                        }
                        if (m.video()) return;
                        if ("image/webp".equals(m.mime) || PhotoHdr.needsOriginal(g, m)) {
                            token.decodePhoto(g, m, image, state, failure);
                            return;
                        }
                        request(
                                full(g, m, true).priority(Priority.IMMEDIATE),
                                image,
                                () -> {
                                    if (state.getTag() != token || g.isDestroyed()) return;
                                    String key =
                                            ThumbnailStore.displayKey(
                                                    m, windowWidth(g), windowHeight(g));
                                    if (g.thumbnails.find(key, m) == null) {
                                        failure.run();
                                        return;
                                    }
                                    g.io.execute(
                                            () -> {
                                                g.thumbnails.discard(key);
                                                g.runOnUiThread(
                                                        () -> {
                                                            if (state.getTag() == token
                                                                    && !g.isDestroyed())
                                                                bind(
                                                                        g, m, image, state,
                                                                        true, ready);
                                                        });
                                            });
                                },
                                () -> {
                                    if (state.getTag() == token
                                            && g.viewer != null
                                            && !g.isDestroyed()) {
                                        g.viewer.loaded(image);
                                        g.recent.retain(
                                                m,
                                                image.getWidth(),
                                                image.getHeight(),
                                                image.getDrawable());
                                    }
                                });
                    } else {
                        var original = original(g, m, edge);
                        if (displayEdge > 0) original.dontAnimate();
                        request(
                                original,
                                image,
                                failure,
                                () -> {
                                    if (state.getTag() != token || g.isDestroyed()) return;
                                    if (waitForDuration) ready.run();
                                    if (!m.removed && !m.privatePreview() && !m.trash && m.remote == null && edge <= 512)
                                        g.recent.keepTile(name(m, edge), original, image.getDrawable(), edge);
                                });
                    }
                };
        Runnable source =
                () -> {
                    if (state.getTag() != token || g.isDestroyed()) return;
                    if (!detail && !remoteTile && m.video()) token.observeFirstFrame(g, m, image, state);
                    if (remoteTile) {
                        token.cancel = g.net.previews.add(m, edge, name(m, edge), bitmap -> {
                            if (state.getTag() != token || g.isDestroyed()) return;
                            token.cancel = null;
                            m.previewFailed = bitmap == null;
                            if (bitmap == null) {
                                image.setImageDrawable(null);
                            } else image.setImageBitmap(bitmap);
                            ready.run();
                        });
                    } else if (detail && m.remote != null && m.video()) load.run();
                    else if (m.uri == null) token.cancel = g.net.fetch(m, load, failure);
                    else load.run();
                };
        if (detail
                || !cached(
                        g,
                        m,
                        edge, displayEdge,
                        image,
                        false,
                        () -> {
                            if (state.getTag() == token && !g.isDestroyed()) ready.run();
                        },
                        source)) source.run();
    }

    // 由系统直接按窗口大小解码，保留增益图和动画，避免二次绘制到普通位图。
    private void decodePhoto(Gallery g, Media item, ImageView image, TextView state, Runnable failure) {
        var uri = item.uri;
        int width = windowWidth(g), height = windowHeight(g);
        var cached = g.recent.hdrImage(item, width, height);
        if (cached != null) {
            image.setImageBitmap(cached.image());
            // 等当前页完成邻图和下载窗口的交接，再启动高光动画。
            image.post(() -> {
                if (state.getTag() == this && g.viewer != null && !g.isDestroyed())
                    g.viewer.loaded(image, cached.base());
            });
            return;
        }
        var task = g.io.submit(() -> {
            Drawable decoded = decode(g, item, uri, width, height);
            Bitmap base = PhotoHdr.baseLayer(decoded);
            g.runOnUiThread(() -> {
                if (g.isDestroyed() || state.getTag() != this || g.viewer == null) return;
                cancel = null;
                if (decoded == null) {
                    request(full(g, item, true).dontTransform().priority(Priority.IMMEDIATE),
                            image, failure, () -> {
                                if (state.getTag() == this && g.viewer != null) g.viewer.loaded(image);
                            });
                    return;
                }
                Glide.with(g).clear(image);
                image.setImageDrawable(decoded);
                g.recent.rememberHdr(item, width, height, decoded, base);
                if (android.os.Build.VERSION.SDK_INT >= 34
                        && decoded instanceof android.graphics.drawable.BitmapDrawable still
                        && !PhotoHdr.hasHdr(decoded) && still.getBitmap().getColorSpace() != null
                        && still.getBitmap().getColorSpace().isSrgb()) item.checkedSdr = true;
                if (decoded instanceof AnimatedImageDrawable animation) cancel = animation::stop;
                g.viewer.loaded(image, base);
            });
        });
        cancel = () -> task.cancel(true);
    }

    private static Drawable decode(Gallery g, Media item, android.net.Uri uri, int width, int height) {
        return decode(g, item, uri, width, height, 0);
    }

    // 放大时按源图比例限制总像素，避免全景图或高像素照片撑满内存。
    static Drawable decode(Gallery g, Media item, android.net.Uri uri, int width, int height, long pixels) {
        Drawable result;
        try {
            var source = "file".equals(uri.getScheme())
                    ? ImageDecoder.createSource(new java.io.File(uri.getPath()))
                    : ImageDecoder.createSource(g.getContentResolver(), uri);
            result = ImageDecoder.decodeDrawable(source, (decoder, info, src) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                if (uri.equals(item.uri)) item.sourceEdge = Math.max(w, h);
                float scale = Math.min((float) width / w, (float) height / h);
                if (pixels > 0) {
                    if (info.isAnimated()) throw new IllegalArgumentException();
                    // 广色域解码可能使用每像素八字节的浮点位图。
                    boolean wide = info.getColorSpace() != null && info.getColorSpace().isWideGamut();
                    double limit = Math.sqrt((double) pixels / (wide ? 2 : 1) / w / h);
                    scale = Math.min(scale, (float) limit);
                }
                if (scale > 0 && scale < 1)
                    decoder.setTargetSize(Math.max(1, Math.round(w * scale)),
                            Math.max(1, Math.round(h * scale)));
            });
        } catch (java.io.IOException | RuntimeException | OutOfMemoryError unavailable) {
            result = null;
        }
        return result;
    }

    private static int windowWidth(Gallery g) {
        return g.root.getWidth();
    }

    private static int windowHeight(Gallery g) {
        return g.root.getHeight();
    }

    // 大图仅使用源文件或同一版本、相同显示尺寸的无损解码结果。
    static RequestBuilder<Drawable> full(Gallery g, Media m) {
        return full(g, m, false);
    }

    private static RequestBuilder<Drawable> full(Gallery g, Media m, boolean primary) {
        var builder =
                Glide.with(g)
                        .load(m.uri)
                        .signature(new ObjectKey(m.contentKey()))
                        .diskCacheStrategy(DiskCacheStrategy.NONE)
                        .skipMemoryCache(m.privatePreview() || m.trash || m.remote != null)
                        .centerInside();
        if ("image/tiff".equals(m.mime)) builder.set(PhotoFormats.MIME, m.mime);
        int w = windowWidth(g), h = windowHeight(g);
        // 缺缩略图时需要从当前解码结果缩出一张小图，避免再解码原文件。
        if (primary && m.remote != null && previewFile(g, m) == null) builder.disallowHardwareConfig();
        if (w <= 0 || h <= 0) return builder;
        builder.override(w, h);
        if (m.privatePreview() || m.trash || m.remote != null || !m.mime.equals("image/jpeg") || (long) w * h > 2600000L)
            return builder;
        builder.disallowHardwareConfig();
        if (g.recent.source(m)) return builder;
        String name = ThumbnailStore.displayKey(m, w, h);
        var file = g.thumbnails.find(name, m);
        if (file == null) return builder;
        var display =
                Glide.with(g)
                        .load(file)
                        .diskCacheStrategy(DiskCacheStrategy.NONE)
                        .override(w, h)
                        .dontTransform()
                        .downsample(DownsampleStrategy.NONE);
        return primary ? display : display.error(builder);
    }

    // 远处的本地照片只保留静态预览，进入邻页时连同视图一起移交。
    static RequestBuilder<Bitmap> smallPhoto(Gallery g, Media item) {
        return Glide.with(g).asBitmap().load(item.uri)
                .set(PhotoFormats.MIME, item.mime)
                .signature(new ObjectKey(item.contentKey()))
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .skipMemoryCache(item.privatePreview() || item.trash || item.remote != null)
                .override(720, 960).centerInside().priority(Priority.LOW);
    }

    static void preloadPhoto(Gallery g, Media item, ImageView view, Runnable finished) {
        request(smallPhoto(g, item), view, () -> g.root.post(finished), finished);
    }

    private record Ready(Media item, String version, int width, int height) {}

    static void markReady(Gallery g, Media item, ImageView view) {
        view.setTag(new Ready(item, item.contentKey(), windowWidth(g), windowHeight(g)));
    }

    static boolean ready(Gallery g, Media item, ImageView view) {
        return view.getTag() instanceof Ready frame && frame.item == item && !item.removed
                && frame.width == windowWidth(g) && frame.height == windowHeight(g)
                && frame.version.equals(item.contentKey()) && item.uri != null
                && view.getDrawable() != null && !PhotoHdr.needsOriginal(g, item);
    }

    private static boolean stillPhoto(Media item) {
        return item != null && item.uri != null && !item.removed && !item.trash && !item.privatePreview()
                && ("image/jpeg".equals(item.mime) || "image/bmp".equals(item.mime));
    }

    static boolean retainable(Gallery g, Media item, ImageView view) {
        return stillPhoto(item) && !PhotoHdr.needsOriginal(g, item)
                && view.getDrawable() instanceof android.graphics.drawable.BitmapDrawable bitmap
                && !PhotoHdr.hasHdr(bitmap) && !bitmap.getBitmap().isRecycled()
                && bitmap.getBitmap().getAllocationByteCount() <= PhotoBudget.limit();
    }

    // HDR 屏幕上的 JPEG 要走与详情页相同的系统解码器，不能把普通预览当成最终画面。
    private static final class Neighbor {
        java.util.concurrent.Future<?> task;
    }

    static void cancelNeighbor(ImageView view) {
        if (view != null && view.getTag() instanceof Neighbor job) {
            view.setTag(null);
            if (job.task != null) job.task.cancel(true);
        }
    }

    static void neighbor(Gallery g, Media item, ImageView view) {
        if (ready(g, item, view) || view.getTag() instanceof Neighbor) return;
        int w = windowWidth(g), h = windowHeight(g);
        boolean reusable = stillPhoto(item) && PhotoBudget.fits(w, h, item.width, item.height, PhotoBudget.limit());
        var job = new Neighbor();
        view.setTag(job);
        if (reusable && PhotoHdr.needsOriginal(g, item)) {
            var uri = item.uri;
            job.task = g.io.submit(() -> {
                Drawable decoded = decode(g, item, uri, w, h);
                g.runOnUiThread(() -> {
                    if (g.isDestroyed() || view.getTag() != job) return;
                    view.setTag(null);
                    if (!(decoded instanceof android.graphics.drawable.BitmapDrawable bitmap)
                            || !uri.equals(item.uri) || item.removed || w != windowWidth(g) || h != windowHeight(g)
                            || PhotoHdr.hasHdr(bitmap) || bitmap.getBitmap().getColorSpace() == null
                            || !bitmap.getBitmap().getColorSpace().isSrgb()) return;
                    item.checkedSdr = true;
                    Glide.with(g).clear(view);
                    view.setImageDrawable(decoded);
                    markReady(g, item, view);
                });
            });
            return;
        }
        var next = full(g, item).priority(Priority.LOW);
        if (!reusable) next.override(720, 960);
        else next.disallowHardwareConfig();
        var cached = previewFile(g, item);
        if (cached != null)
            next.thumbnail(Glide.with(g).load(cached).diskCacheStrategy(DiskCacheStrategy.NONE));
        request(next, view, () -> {
            if (view.getTag() == job) view.setTag(null);
        }, () -> {
            if (view.getTag() != job) return;
            view.setTag(null);
            if (reusable && w == windowWidth(g) && h == windowHeight(g) && retainable(g, item, view))
                markReady(g, item, view);
        });
    }

    static void cover(Gallery g, Media m, ImageView image, int edge) {
        image.setTag(m);
        Runnable source =
                () -> {
                    if (!g.net.previews.session().ended && image.getTag() == m && !g.isDestroyed()) original(g, m, edge).into(image);
                };
        if (!cached(g, m, edge, 0, image, true, () -> {}, source)) source.run();
    }

    // 打开详情及左右滑动时只查本地缩略图，不抢占当前原图的网络请求。
    static java.io.File previewFile(Gallery g, Media m) {
        if (m.privatePreview()) return null;
        for (int edge : new int[] {512, 256, 1024}) {
            var file = g.thumbnails.find(name(m, edge), m);
            if (file != null) return file;
        }
        return null;
    }

    static boolean preview(Gallery g, Media m, ImageView view) {
        if (m.remote != null && g.net.previews.showRecent(m, view)) return true;
        var file = previewFile(g, m);
        if (file == null) return false;
        Glide.with(g).asBitmap().load(file).diskCacheStrategy(DiskCacheStrategy.NONE)
                .override(com.bumptech.glide.request.target.Target.SIZE_ORIGINAL)
                .dontTransform().into(view);
        return true;
    }

    static String name(Media m, int edge) {
        return m.contentKey() + "." + edge + ".sealed.thumb";
    }

    private static java.io.File tileFile(Gallery g, Media item, int edge) {
        var file = g.thumbnails.find(name(item, edge), item);
        if (file == null && edge != 512) file = g.thumbnails.find(name(item, 512), item);
        if (file == null && item.remote != null && edge != 256)
            file = g.thumbnails.find(name(item, 256), item);
        if (file == null && item.remote != null && edge != 1024)
            file = g.thumbnails.find(name(item, 1024), item);
        return file;
    }

    private static RequestBuilder<Bitmap> tileRequest(Gallery g, java.io.File file, boolean remote, int edge) {
        // 网络缩略图本身已经按档位缩小，同一文件的内存缓存不再按不同列宽拆分。
        int size = remote ? Target.SIZE_ORIGINAL : edge;
        return Glide.with(g).asBitmap().load(file)
                .diskCacheStrategy(DiskCacheStrategy.NONE).override(size, size)
                .dontTransform().downsample(DownsampleStrategy.NONE);
    }

    // 最终排序改变首屏时，在后台准备即将显示的本地缓存。未命中不发网络请求。
    static void prepareFirstRows(Gallery g, java.util.List<Media> items, int width, int count) {
        var requests = new java.util.ArrayList<com.bumptech.glide.request.FutureTarget<Bitmap>>();
        long deadline = android.os.SystemClock.uptimeMillis() + 100;
        try {
            for (int i = 0; i < Math.min(items.size(), count); i++) {
                var item = items.get(i);
                int edge = Tiles.remoteEdge(item, width, 0);
                var file = tileFile(g, item, edge);
                if (file != null) requests.add(tileRequest(g, file, true, edge).submit());
            }
            for (var request : requests) {
                long remaining = deadline - android.os.SystemClock.uptimeMillis();
                if (remaining <= 0) break;
                try {
                    request.get(remaining, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.ExecutionException ignored) {
                    // 正常绑定时处理损坏的缓存。
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.CancellationException ignored) {
            // 慢存储不继续等待。
        } finally {
            for (var request : requests) Glide.with(g.getApplicationContext()).clear(request);
        }
    }

    private static boolean cached(
            Gallery g, Media m, int edge, int displayEdge, ImageView image, boolean cover, Runnable ready, Runnable source) {
        if (m.privatePreview() || m.trash) return false;
        if (m.remote != null && g.net.previews.showRecent(m, image)) {
            ready.run();
            return true;
        }
        if (m.remote == null && g.recent.tile(name(m, edge))) return false;
        var cachedFile = tileFile(g, m, edge);
        if (cachedFile == null) return false;
        var cached = tileRequest(g, cachedFile, m.remote != null, edge);
        // 只缩小内存中的显示副本。原文件、缓存键、写盘档位和比例来源不变。
        if (displayEdge > 0)
            cached = cached.override(displayEdge, displayEdge).downsample(DownsampleStrategy.CENTER_INSIDE);
        if (cover) cached = cached.disallowHardwareConfig();
        // 网络相册在解码完成后隐藏占位并记录下次排版需要的比例。
        if (m.remote == null) ready.run();
        request(
                cached,
                image,
                () -> {
                    // 缓存损坏或被系统回收时，离开 Glide 回调后再回退到源文件。
                    if (g.isDestroyed()) return;
                    g.io.execute(
                            () -> {
                                g.thumbnails.discard(cachedFile);
                                g.runOnUiThread(source);
                            });
                },
                m.remote == null ? null : ready);
        return true;
    }

    private static RequestBuilder<Bitmap> original(Gallery g, Media m, int edge) {
        var request =
                Glide.with(g)
                        .asBitmap()
                        .load(m.uri)
                        .diskCacheStrategy(DiskCacheStrategy.NONE)
                        .signature(new ObjectKey(m.contentKey()))
                        .override(edge, edge)
                        .downsample(DownsampleStrategy.CENTER_INSIDE);
        if ("image/tiff".equals(m.mime)) request.set(PhotoFormats.MIME, m.mime);
        // 指定时间以绕过系统预制的缩略图，保留 Glide 默认视频解码作为兜底。
        if (m.video()) request.frame(0).set(VideoThumbnail.VIDEO, m)
                .set(VideoThumbnail.CANCELLED, g.net.previews.session());
        if (m.privatePreview() || m.trash || (m.remote != null && m.scope.equals("local")))
            return request.skipMemoryCache(true).fitCenter();
        return request.disallowHardwareConfig()
                .transform(g.thumbnails.writer(m, name(m, edge)).during(g.net.previews.session()))
                .transition(BitmapTransitionOptions.withCrossFade(FADE_MS));
    }

    private static <T> void request(
            RequestBuilder<T> request, ImageView image, Runnable failure, Runnable loaded) {
        request.listener(
                        new RequestListener<T>() {
                            @Override
                            public boolean onLoadFailed(
                                    GlideException error,
                                    Object model,
                                    Target<T> target,
                                    boolean first) {
                                failure.run();
                                return false;
                            }

                            @Override
                            public boolean onResourceReady(
                                    T resource,
                                    Object model,
                                    Target<T> target,
                                    DataSource source,
                                    boolean first) {
                                if (loaded != null)
                                    new android.os.Handler(android.os.Looper.getMainLooper())
                                            .post(loaded);
                                return false;
                            }
                        })
                .into(image);
    }
}
