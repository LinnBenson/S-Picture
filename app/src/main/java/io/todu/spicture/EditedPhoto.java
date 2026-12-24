package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.ContentValues;
import android.graphics.*;
import android.net.Uri;
import android.provider.MediaStore;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;

import java.io.File;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** 后台导出静态副本，只有完成编码后才向媒体库公开。 */
final class EditedPhoto {
    static final class ImageTooLarge extends RuntimeException {}

    private static final int PREVIEW_PIXELS = 2400000;

    static String destination(Media m) {
        if (m.remote == null && (m.path.startsWith("DCIM/") || m.path.startsWith("Pictures/")))
            return m.path;
        return "Pictures/S Picture/";
    }

    private static Bitmap decode(Gallery g, Uri uri, boolean preview, boolean allowFallback) throws Exception {
        try {
            var source = "file".equals(uri.getScheme())
                    ? ImageDecoder.createSource(new File(uri.getPath()))
                    : ImageDecoder.createSource(g.getContentResolver(), uri);
            return ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);

                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                // 导出时不以 Java 堆余量推算位图上限，只排除单张位图无法表示的尺寸。
                if (!preview) {
                    if ((long) w * h > Integer.MAX_VALUE / 4) throw new ImageTooLarge();
                    return;
                }
                double scale = Math.min(Math.sqrt((double) PREVIEW_PIXELS / w / h),
                        4096d / Math.max(w, h));
                if (scale < 1) decoder.setTargetSize(Math.max(1, (int) (w*scale)),
                        Math.max(1, (int) (h*scale)));
            });
        } catch (IOException unsupported) {
            if (!allowFallback) throw unsupported;
            // 系统未识别的格式沿用查看器已注册的解码器。
            var glide = Glide.with(g.getApplicationContext());
            int edge = preview ? (int) Math.sqrt(PREVIEW_PIXELS) : com.bumptech.glide.request.target.Target.SIZE_ORIGINAL;
            var task = glide.asBitmap().load(uri).disallowHardwareConfig().centerInside()
                    .diskCacheStrategy(DiskCacheStrategy.NONE).skipMemoryCache(true).submit(edge, edge);
            try {
                return task.get().copy(Bitmap.Config.ARGB_8888, false);
            } finally {
                glide.clear(task);
            }
        }
    }

    static Bitmap preview(Gallery g, Uri uri) throws Exception {
        return decode(g, uri, true, true);
    }

    static void save(Gallery g, Media item, PhotoTransform transform, BooleanSupplier cancelled)
            throws Exception {
        Bitmap output = renderOriginal(g, item.uri, transform, true, cancelled);
        try {
            if (!cancelled.getAsBoolean()) publish(g, item, output, output.hasAlpha() || "image/png".equals(item.mime), cancelled);
        } finally {
            output.recycle();
        }
    }

    static Bitmap renderOriginal(Gallery g, Uri uri, PhotoTransform transform, boolean allowSdr,
            BooleanSupplier stopped)
            throws Exception {
        if (stopped.getAsBoolean()) throw new java.io.InterruptedIOException();
        Bitmap region = CropRegion.decode(g, uri, transform);
        if (region != null) return region;
        Bitmap source = decode(g, uri, false, allowSdr);
        try {
            if (stopped.getAsBoolean()) throw new java.io.InterruptedIOException();
            transform.marks.prepare(source, stopped);
            if (stopped.getAsBoolean()) throw new java.io.InterruptedIOException();
            Bitmap result = render(source, transform);
            if (!allowSdr && EditedHdr.gain(source) && !EditedHdr.gain(result)) {
                result.recycle();
                throw new IOException("无法保留原图增益");
            }
            return result;
        } finally {
            transform.marks.releaseExport();
            source.recycle();
        }
    }

    // 让输出和模糊图沿用原图的 RGB 色彩空间。
    static Bitmap surface(Bitmap source, int width, int height) {
        ColorSpace space = source.getColorSpace();
        return space != null && space.getModel() == ColorSpace.Model.RGB
                ? Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, true, space)
                : Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }

    private static Bitmap render(Bitmap source, PhotoTransform edit) {
        int w = source.getWidth(), h = source.getHeight();
        RectF crop = edit.crop;
        int width = Math.max(1, Math.round((edit.sideways() ? h : w) * crop.width()));
        int height = Math.max(1, Math.round((edit.sideways() ? w : h) * crop.height()));
        float sx = width / crop.width(), sy = height / crop.height();
        var dest = new RectF(0, 0, sx, sy);
        dest.offset(-crop.left*sx, -crop.top*sy);
        var output = surface(source, width, height);
        try {
            output.setHasAlpha(source.hasAlpha());
            Matrix matrix = edit.matrix(w, h, dest);
            edit.marks.draw(new Canvas(output), source, matrix, new Paint(Paint.FILTER_BITMAP_FLAG));
            EditedHdr.apply(source, output, edit, matrix);
            return output;
        } catch (RuntimeException | OutOfMemoryError failure) {
            output.recycle();
            throw failure;
        }
    }

    private static void publish(Gallery g, Media m, Bitmap result, boolean png,
            BooleanSupplier cancelled) throws IOException {
        var resolver = g.getContentResolver();
        long modified = PhotoTimes.modified(resolver, m);
        var metadata = PhotoMetadata.read(resolver, m);
        long taken = m.remote == null ? m.time : PhotoTimes.taken(metadata, m.time);
        var values = new ContentValues();
        String name = m.name;
        if (name.lastIndexOf('.') > 0) name = name.substring(0, name.lastIndexOf('.'));
        values.put("_display_name", name + tr(R.string.ui_edited_suffix) + (png ? ".png" : ".jpg"));
        values.put("relative_path", destination(m));
        values.put("mime_type", png ? "image/png" : "image/jpeg");
        if (taken > 0) values.put(MediaStore.Images.Media.DATE_TAKEN, taken);
        values.put("is_pending", 1);
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null || uri.equals(m.uri)) throw new IOException();
        boolean done = false;
        try {
            try (var stream = resolver.openOutputStream(uri)) {
                var format = png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
                if (stream == null || !result.compress(format, 100, stream)) throw new IOException();
            }
            if (cancelled.getAsBoolean()) return;
            PhotoMetadata.copy(resolver, metadata, taken, uri);
            if (EditedHdr.gain(result)) {
                try (var input = resolver.openInputStream(uri)) {
                    EditedHdr.verify(input);
                }
            }
            PhotoTimes.restoreCopy(resolver, uri, modified);
            values.clear();
            values.put("is_pending", 0);
            done = resolver.update(uri, values, null, null) == 1;
            if (!done) throw new IOException();
            PhotoTimes.recheck(resolver, uri, modified);
        } finally {
            if (!done) resolver.delete(uri, null, null);
        }
    }
}
