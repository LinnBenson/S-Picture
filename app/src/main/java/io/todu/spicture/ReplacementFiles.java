package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import androidx.exifinterface.media.ExifInterface;

import java.io.*;
import android.provider.MediaStore;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** 本机照片和实况共用备份、校验与回滚流程。临时文件不进入系统媒体库。 */
final class ReplacementFiles {
    private final File directory;
    File original;
    final File video, outputVideo;
    private final File photo;
    final File result;
    int width, height;
    private final Media item;
    private final boolean staticOnly;
    final String outputName, outputMime;
    private final boolean convert;
    private final ContentResolver resolver;
    private boolean keepOriginal;
    boolean originalUnverified;
    // 异常只向界面传递操作阶段，不显示包含文件名或位置的底层错误。
    String failure = tr(R.string.ui_cannot_read_original);

    ReplacementFiles(Gallery g, Media item, boolean staticOnly, boolean transformVideo) throws IOException {
        this.staticOnly = staticOnly;
        convert = staticOnly && !staticFormat(item);
        int dot = item.name.lastIndexOf('.');
        outputName = convert ? (dot > 0 ? item.name.substring(0, dot) : item.name) + ".png" : item.name;
        outputMime = convert ? "image/png" : item.mime;
        resolver = g.getContentResolver();
        this.item = item;
        directory = WorkDirectories.create(g, WorkDirectories.EDIT);
        String suffix = switch (item.mime) {
            case "image/heic", "image/heif" -> ".heic";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            default -> ".jpg";
        };
        // 原始扩展名仅用于选择解码器，不允许文件名参与临时路径拼接。
        String extension = dot >= 0 ? item.name.substring(dot) : "";
        original = new File(directory, "input" + (convert
                ? (extension.matches("[.][A-Za-z0-9]{1,12}") ? extension : ".img") : suffix));
        video = new File(directory, "clip.mp4");
        outputVideo = transformVideo ? new File(directory, "edited.mp4") : video;
        photo = new File(directory, "still.jpg");
        result = new File(directory, "result" + (convert ? ".png" : suffix));
    }

    static boolean staticFormat(Media item) {
        return HeicPhoto.supports(item) || "image/jpeg".equals(item.mime)
                || "image/png".equals(item.mime) || "image/webp".equals(item.mime);
    }

    static boolean supports(Media item) {
        return "image/jpeg".equals(item.mime) || item.motion <= 0
                && (HeicPhoto.supports(item) || "image/png".equals(item.mime) || "image/webp".equals(item.mime));
    }

    void prepare(BooleanSupplier stopped) throws IOException {
        Uri source = item.remote == null ? MediaStore.setRequireOriginal(item.uri) : item.uri;
        try (var in = resolver.openInputStream(source); var out = new FileOutputStream(original)) {
            new TransferBytes(item.size, false, stopped).copy(in, out);
            out.getFD().sync();
        }
        failure = tr(R.string.ui_format_cannot_be_overwritten);
        if (staticOnly) {
            if (item.vault != null || item.trash)
                throw new IOException();
            return;
        }
        if (item.motion <= 0) {
            if (HeicPhoto.supports(item)) HeicPhoto.check(original);
            else StaticPhoto.check(original, item.mime);
            return;
        }
        failure = tr(R.string.ui_motion_video_extraction_failed);
        try (var in = new FileInputStream(original); var out = new FileOutputStream(video)) {
            if (in.read() != 255 || in.read() != 216 || item.motion <= 0 || item.motion >= item.size)
                throw new IOException();
            if (item.samsungOffset >= 0) {
                // 重新读取原片目录，避免图库索引过期或将视频后的厂商数据交给转码器。
                var clip = SamsungMotion.find(in.getChannel(), original.length());
                if (clip == null || clip.offset() != item.samsungOffset || clip.length() != item.motion)
                    throw new IOException();
                in.getChannel().position(clip.offset());
                byte[] buffer = new byte[65536];
                for (long left = clip.length(); left > 0;) {
                    if (stopped.getAsBoolean()) throw new InterruptedIOException();
                    int n = in.read(buffer, 0, (int) Math.min(left, buffer.length));
                    if (n <= 0) throw new EOFException();
                    out.write(buffer, 0, n);
                    left -= n;
                }
                return;
            }
            in.getChannel().position(item.size - item.motion);
            new TransferBytes(item.motion, false, stopped).copy(in, out);
        }
    }

    void assemble(Gallery g, PhotoTransform transform, BooleanSupplier stopped) throws Exception {
        boolean live = !staticOnly && item.motion > 0;
        if (live) checkVideo();
        if (stopped.getAsBoolean()) throw new InterruptedIOException();
        failure = tr(R.string.ui_decoding_or_cropping_failed);
        boolean jpeg = item.mime.equals("image/jpeg");
        var size = jpeg && !live && !staticOnly ? JpegEdit.lossless(original, photo, transform) : null;
        boolean hdr = false;
        if (size != null) {
            width = size.width();
            height = size.height();
        } else {
            hdr = encode(g, transform, stopped, jpeg);
            if (jpeg && !hdr && !live && photo.length() > original.length()
                    && (long) width * height <= 24_000_000 && !stopped.getAsBoolean())
                JpegEdit.compact(photo, result);
        }
        failure = tr(R.string.ui_cannot_write_photo_metadata);
        if (jpeg) assembleJpeg(width, height, live, hdr);
        if (staticOnly || HeicPhoto.supports(item)) verifyStill(width, height);
        if (hdr && jpeg) {
            failure = tr(R.string.ui_hdr_gain_map_verification_failed);
            try (var in = new FileInputStream(result)) {
                EditedHdr.verify(in);
            }
        }
        failure = tr(R.string.ui_cropped_size_mismatch);
        var opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(result.getPath(), opts);
        if (opts.outWidth != width || opts.outHeight != height || !(outputMime.equals(opts.outMimeType) || HeicPhoto.supports(item)
                        && ("image/heic".equals(opts.outMimeType) || "image/heif".equals(opts.outMimeType))))
            throw new IOException();
    }

    private boolean encode(Gallery g, PhotoTransform transform, BooleanSupplier stopped, boolean jpeg)
            throws Exception {
        var bitmap = EditedPhoto.renderOriginal(g, Uri.fromFile(original), transform, staticOnly, stopped);
        width = bitmap.getWidth();
        height = bitmap.getHeight();
        failure = tr(R.string.ui_photo_encoding_failed);
        boolean hdr = EditedHdr.gain(bitmap);
        try {
            if (HeicPhoto.supports(item)) {
                failure = tr(R.string.ui_heic_encoding_unavailable);
                if (hdr || bitmap.hasAlpha()
                        || bitmap.getColorSpace() != null && bitmap.getColorSpace().isWideGamut())
                    throw new IOException();
                HeicPhoto.encode(original, photo, result, bitmap, item.time);
            } else if (staticOnly && !jpeg) {
                var format = "image/png".equals(outputMime) ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.WEBP_LOSSLESS;
                try (var stream = new FileOutputStream(result)) {
                    if (!bitmap.compress(format, 100, stream)) throw new IOException();
                }
                ExifInterface metadata;
                try {
                    metadata = new ExifInterface(original);
                } catch (IOException unsupported) {
                    if (!convert) throw unsupported;
                    metadata = null;
                }
                PhotoMetadata.write(metadata, new ExifInterface(result), item.time);
            } else if (jpeg) {
                try (var stream = new FileOutputStream(photo)) {
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream)) throw new IOException();
                }
            } else StaticPhoto.encode(original, result, bitmap, item);
        } finally {
            bitmap.recycle();
        }
        return hdr;
    }

    private void assembleJpeg(int width, int height, boolean live, boolean hdr) throws IOException {
        var metadata = new ExifInterface(original);
        if (staticOnly) {
            // 从新编码的静态底图开始，只写拍摄字段，不复制实况 XMP、SEF 或旧视频。
            PhotoMetadata.write(metadata, new ExifInterface(photo), item.time);
            if (!photo.renameTo(result)) throw new IOException();
            failure = tr(R.string.ui_static_verification_failed);
            StaticPhoto.check(result, item.mime);
            return;
        }
        if (hdr || live && item.samsungOffset >= 0) {
            // 三星原片的分数、时区和厂商字段直接按原始字节保留，避免字符串往返丢失精度。
            byte[] exif = null;
            if (live && item.samsungOffset >= 0 && metadata.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null) {
                failure = tr(R.string.ui_cannot_read_photo_metadata);
                exif = JpegMetadata.croppedExif(original, width, height);
            } else {
                PhotoMetadata.write(metadata, new ExifInterface(photo), item.time);
            }
            if (!live) {
                if (!photo.renameTo(result)) throw new IOException();
            } else {
                failure = tr(R.string.ui_cannot_write_or_verify_motion_index);
                MotionJpegWriter.assemble(photo, outputVideo, result, item.samsungOffset >= 0, exif);
                failure = tr(R.string.ui_cannot_decode_samsung_motion_clip);
                if (item.samsungOffset >= 0) verifySamsungResult(width, height);
            }
            failure = tr(R.string.ui_metadata_verification_failed);
            PhotoMetadata.verify(metadata, new ExifInterface(result), item.time);
            return;
        }
        boolean hasCaptureDate = metadata.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null;
        if (!hasCaptureDate)
            PhotoMetadata.rebuild(metadata, new ExifInterface(photo), item.time);
        try (var out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(result)));
                var jpeg = new FileInputStream(photo);
                var mp4 = live ? new FileInputStream(outputVideo) : null) {
            if (jpeg.read() != 255 || jpeg.read() != 216) throw new IOException();
            out.writeShort(0xffd8);
            JpegMetadata.write(original, out, width, height, outputVideo.length(), hasCaptureDate);
            CacheCipher.copy(jpeg, out);
            if (live) CacheCipher.copy(mp4, out);
        }
        if (live) try (var in = new FileInputStream(result)) {
            if (MotionRange.read(in, result.length()) != outputVideo.length()) throw new IOException();
        }
        PhotoMetadata.verify(metadata, new ExifInterface(result), item.time);
    }

    // 在请求覆盖权限之前，从最终文件实际解码静帧和动态片段。
    private void verifyStill(int width, int height) throws IOException {
        var opts = new BitmapFactory.Options();
        opts.inSampleSize = Math.max(1, Math.max(width, height) / 256);
        Bitmap still = BitmapFactory.decodeFile(result.getPath(), opts);
        if (still == null) throw new IOException();
        still.recycle();
    }

    private void verifySamsungResult(int width, int height) throws IOException {
        verifyStill(width, height);
        try (var in = new FileInputStream(result); var reader = new MediaMetadataRetriever()) {
            var clip = SamsungMotion.find(in.getChannel(), result.length());
            if (clip == null) throw new IOException();
            reader.setDataSource(in.getFD(), clip.offset(), clip.length());
            checkFrame(reader);
        }
    }

    private static void checkFrame(MediaMetadataRetriever reader) throws IOException {
        Bitmap frame = reader.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 128, 128);
        if (frame == null) throw new IOException();
        frame.recycle();
    }

    // ISO 6709 坐标在重新封装后可能改变小数位数，缺失坐标或海拔仍拒绝覆盖。
    private void checkVideo() throws Exception {
        failure = tr(R.string.ui_cannot_read_motion_video);
        try (var before = new MediaMetadataRetriever(); var after = new MediaMetadataRetriever()) {
            before.setDataSource(video.getPath());
            if (outputVideo == video) {
                // 原片段直接封装时只检查可解码性，三星实况在封装完成后检查。
                if (item.samsungOffset < 0) checkFrame(before);
                return;
            }
            failure = tr(R.string.ui_motion_video_location_mismatch);
            String location = before.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION);
            if (location != null) MotionLocation.restore(outputVideo, location);
            after.setDataSource(outputVideo.getPath());
            if (location != null && !MotionLocation.same(location,
                    after.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)))
                throw new IOException();
            failure = tr(R.string.ui_unexpected_motion_video_duration);
            int duration = MediaMetadataRetriever.METADATA_KEY_DURATION;
            int audio = MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO;
            long old = Long.parseLong(before.extractMetadata(duration));
            long now = Long.parseLong(after.extractMetadata(duration));
            if (now <= 0 || Math.abs(now - old) > 200) throw new IOException();
            failure = tr(R.string.ui_motion_video_audio_missing);
            if (before.extractMetadata(audio) != null && after.extractMetadata(audio) == null)
                throw new IOException();
            failure = tr(R.string.ui_cannot_decode_motion_frames);
            if (item.samsungOffset < 0) checkFrame(after);
        }
    }

    // 在系统授权后再次核对原件，写入后逐块读回，失败时保留回滚所需的备份。
    void replace() throws IOException {
        failure = tr(R.string.ui_original_changed_or_unreadable);
        // 原片版本不一致时不能以新内容为底图直接重试。
        originalUnverified = true;
        verify(original);
        originalUnverified = false;
        failure = tr(R.string.ui_insufficient_storage);
        if (directory.getUsableSpace() < result.length() + (4L << 20)) throw new IOException();
        long modified = PhotoTimes.modified(resolver, item);
        boolean renamed = false, writing = false;
        // 写回前把临时输入改为受保护的恢复副本，异常退出也不能当作缓存回收。
        File recovery = new File(directory, "original" + original.getName().substring("input".length()));
        if (!original.renameTo(recovery)) throw new IOException();
        original = recovery;
        keepOriginal = true;
        try {
            if (convert) {
                failure = tr(R.string.ui_cannot_convert_original_to_png);
                rename(outputName, outputMime);
                renamed = true;
                // 部分媒体提供方会忽略改名请求，写入前确认扩展名已生效。
                try (var rows = resolver.query(item.uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                        null, null, null)) {
                    if (rows == null || !rows.moveToFirst()
                            || !rows.getString(0).toLowerCase(java.util.Locale.ROOT).endsWith(".png"))
                        throw new IOException();
                }
            }
            failure = tr(R.string.ui_cannot_write_original);
            writing = true;
            write(result, modified);
            failure = tr(R.string.ui_verification_failed_after_writing);
            verify(result);
            PhotoTimes.recheck(resolver, item.uri, modified);
            keepOriginal = false;
        } catch (IOException | RuntimeException failure) {
            if (convert && !renamed) {
                keepOriginal = false;
                throw failure;
            }
            if (writing) write(original, modified);
            if (renamed) rename(item.name, item.mime);
            verify(original);
            PhotoTimes.recheck(resolver, item.uri, modified);
            keepOriginal = false;
            throw failure;
        }
    }

    // 保留媒体库条目和收藏状态，改名失败时不写入异格式内容。
    private void rename(String name, String mime) throws IOException {
        var values = new android.content.ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        if (resolver.update(item.uri, values, null, null) != 1) throw new IOException();
    }

    private void write(File from, long modified) throws IOException {
        try (var in = new FileInputStream(from)) {
            var descriptor = resolver.openFileDescriptor(item.uri, "wt");
            if (descriptor == null) throw new IOException();
            try (var out = new android.os.ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
                CacheCipher.copy(in, out);
                out.getFD().sync();
                PhotoTimes.restore(descriptor, modified);
            }
        }
    }

    private void verify(File expected) throws IOException {
        try (var file = new DataInputStream(new FileInputStream(expected));
                var src = resolver.openInputStream(MediaStore.setRequireOriginal(item.uri))) {
            if (src == null) throw new IOException();
            var actual = new DataInputStream(src);
            byte[] a = new byte[65536], b = new byte[a.length];
            for (long left = expected.length(); left > 0; left -= a.length) {
                int n = (int) Math.min(left, a.length);
                file.readFully(a, 0, n);
                actual.readFully(b, 0, n);
                if (!Arrays.equals(a, b)) throw new IOException();
            }
            if (actual.read() != -1) throw new IOException();
        }
    }

    boolean needsRecovery() {
        return keepOriginal;
    }

    void clear() {
        if (!keepOriginal) original.delete();
        photo.delete();
        video.delete();
        if (outputVideo != video) outputVideo.delete();
        result.delete();
        directory.delete();
        WorkDirectories.finish(directory);
    }
}
