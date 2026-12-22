package io.todu.spicture;

import android.graphics.*;
import androidx.exifinterface.media.ExifInterface;
import android.media.MediaMetadataRetriever;

import androidx.media3.exoplayer.source.ProgressiveMediaSource;

import java.io.*;
import java.util.function.BooleanSupplier;

/** 只保留缩小后的图像，原文件不进入详情页的下载目录。 */
final class RemotePreview {
    // 列表与手动补图共享同一解码顺序和取帧策略，只有预读限制流量。
    static Bitmap decode(Gallery gallery, Server server, Media media, int edge,
            ReadCancellation read, BooleanSupplier foreground, java.util.concurrent.ExecutorService readers) {
        if (server == null || read.getAsBoolean()) return null;
        if (media.video())
            return RemotePreview.video(gallery, server, media.remote, media.size, media, edge, read, foreground);
        // 解码失败后重用已经读到的文件头和区段，不重新建立第二条连接。
        try (var source = server.source(media.remote, media.size, read).observe(media)
                .preview().reuse(new VideoRanges(3))) {
            var original = RemoteActions.localFile(gallery, media);
            if (original != null && original.isFile())
                return OriginalPreview.load(gallery, source, original, edge, read, media.mime);
            if (MediaFormats.specialImage(media.mime)) {
                if (!foreground.getAsBoolean()) return null;
                return OriginalPreview.special(gallery, source, edge, read, media.mime);
            }
            if (!foreground.getAsBoolean()) source.limit(new PreviewBudget(foreground));
            try {
                Bitmap result = RemotePreview.image(source, edge, readers);
                if (read.getAsBoolean()) return null;
                if (result != null) return RemotePreview.fit(result, edge);
            } catch (java.io.IOException | RuntimeException ignored) {
                if (read.getAsBoolean()) return null;
            }
            if (!foreground.getAsBoolean()) return null;
            source.limit(null).preview();
            return OriginalPreview.load(gallery, source, original, edge, read, media.mime);
        } catch (java.io.IOException ignored) {
            return null;
        }
    }

    static Bitmap video(Gallery gallery, Server server, String path, long length, Media media,
            int edge, BooleanSupplier cancelled) {
        return video(gallery, server, path, length, media, edge, cancelled, () -> true);
    }

    static Bitmap video(Gallery gallery, Server server, String path, long length, Media media,
            int edge, BooleanSupplier cancelled, BooleanSupplier foreground) {
        if (cancelled.getAsBoolean()) return null;
        var ranges = server.ranges(media);
        var budget = new PreviewBudget(foreground);
        Bitmap frame = null;
        try (var source = server.source(path, length, cancelled).observe(media).reuse(ranges).videoPreview(budget);
                var reader = new MediaMetadataRetriever()) {
            if (cancelled.getAsBoolean()) return null;
            reader.setDataSource(source);
            frame = VideoThumbnail.read(reader, media, edge, cancelled);
            if (frame != null && media != null && foreground.getAsBoolean()) source.keepForPlayback();
        } catch (IOException | RuntimeException unavailable) {
            // 部分封装格式无法交给系统解析，改用播放器的分段数据源。
        }
        if (frame != null) return fit(frame, edge);
        if (cancelled.getAsBoolean() || !foreground.getAsBoolean() || budget.exhausted()) return null;
        var factory = new ProgressiveMediaSource.Factory(
                () -> new VideoDataSource(server, path, length, cancelled, ranges, budget));
        var uri = VideoDataSource.uri(path.substring(path.lastIndexOf('/') + 1));
        frame = FrameFallback.read(gallery, uri, factory, edge, cancelled);
        return frame == null ? null : fit(frame, edge);
    }

    static Bitmap image(RemoteSource source, int edge, java.util.concurrent.ExecutorService readers)
            throws IOException {
        // 只解析文件头，避免为寻找 EXIF 预览扫完整个文件。
        byte[] header = new byte[(int) Math.min(65536, source.getSize())];
        new DataInputStream(source.input()).readFully(header);
        try {
            Bitmap preview = ExtraImages.preview(source, header, edge);
            if (preview != null) return preview;
        } catch (IOException | RuntimeException invalidPreview) {
            // 不完整的内嵌预览不能阻止系统解码器继续尝试。
            if (!ExtraImages.camera(header)) return null;
        }
        int rotation = 0;
        boolean flipped = false;
        if (header.length >= 2 && header[0] == -1 && header[1] == (byte) 0xd8) {
            // APP1 可能跨过首个 64 KiB，仅读到该段末尾即可拿到内嵌预览。
            header = completeExif(source, header);
            try {
                var exif = new ExifInterface(new ByteArrayInputStream(header));
                rotation = exif.getRotationDegrees();
                flipped = exif.isFlipped();
                Bitmap small = embedded(exif, edge);
                if (small != null) return small;
            } catch (IOException ignored) {
                // 文件头不完整时继续走采样解码。
            }
        }
        var options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(header, 0, header.length, options);
        if (options.outWidth <= 0 && ExtraImages.camera(header)) return null;
        if (options.outWidth <= 0) BitmapFactory.decodeStream(source.input(), null, options);
        if (options.outWidth <= 0) return null;
        options.inJustDecodeBounds = false;
        options.inSampleSize = Math.max(1, Integer.highestOneBit(
                Math.max(options.outWidth, options.outHeight) / edge));
        // 首块已在区段缓存中，小文件无需派发额外线程。
        try (InputStream input = readers == null || source.getSize() <= VideoRanges.BLOCK
                ? source.input() : new PreviewInput(source, readers)) {
            Bitmap frame = BitmapFactory.decodeStream(input, null, options);
            // 个别解码器会在读取中断后返回半张图，不允许它成为固定缩略图。
            if (input instanceof PreviewInput stream && stream.failed()) {
                if (frame != null) frame.recycle();
                return null;
            }
            return orient(frame, rotation, flipped);
        }
    }

    // 采样解码按二次幂缩小，写盘队列只保留实际需要的尺寸。
    static Bitmap fit(Bitmap bitmap, int edge) {
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        int longest = Math.max(width, height);
        if (longest <= edge) return bitmap;
        float factor = (float) edge / longest;
        Bitmap small = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(width * factor)),
                Math.max(1, Math.round(height * factor)), true);
        if (small != bitmap) bitmap.recycle();
        return small;
    }

    private static byte[] completeExif(RemoteSource source, byte[] header) throws IOException {
        for (int i = 2; i + 4 <= header.length && header[i] == (byte) 0xff; ) {
            int marker = header[i + 1] & 255;
            if (marker == 0xda || marker == 0xd9) break;
            int length = ((header[i + 2] & 255) << 8) | (header[i + 3] & 255);
            if (length < 2) break;
            int end = i + 2 + length;
            if (marker == 0xe1 && end > header.length && end <= source.getSize()) {
                byte[] extended = java.util.Arrays.copyOf(header, end);
                source.readAt(header.length, extended, header.length, end - header.length);
                return extended;
            }
            i = end;
        }
        return header;
    }

    static Bitmap embedded(ExifInterface exif, int required) {
        byte[] data = exif.getThumbnail();
        if (data == null) return null;
        var options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        int edge = Math.max(options.outWidth, options.outHeight);
        // 过小的内嵌图无法覆盖卡片，继续对原始图像做采样解码。
        if (edge < required) return null;
        options.inSampleSize = Math.max(1, Integer.highestOneBit(edge / required));
        options.inJustDecodeBounds = false;
        return orient(BitmapFactory.decodeByteArray(data, 0, data.length, options),
                exif.getRotationDegrees(), exif.isFlipped());
    }

    static Bitmap orient(Bitmap bitmap, int rotation, boolean flipped) {
        if (bitmap == null || (rotation == 0 && !flipped)) return bitmap;
        Matrix matrix = new Matrix();
        if (flipped) matrix.postScale(-1, 1);
        matrix.postRotate(rotation);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
    }
}
