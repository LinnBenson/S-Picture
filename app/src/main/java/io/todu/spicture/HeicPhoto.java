package io.todu.spicture;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import androidx.exifinterface.media.ExifInterface;
import androidx.heifwriter.HeifWriter;
import java.io.*;

/** 导出单帧 HEIC。编码器不可用时停止保存，不能把 JPEG 写入 HEIC 原件。 */
final class HeicPhoto {
    static boolean supports(Media item) {
        return "image/heic".equals(item.mime) || "image/heif".equals(item.mime);
    }

    // 编码器只生成一张静态图，含视频、连拍或私有索引的原片不能走覆盖路径。
    static void check(File file) throws IOException {
        checkLayers(file);
        var metadata = new ExifInterface(file);
        if (metadata.getAttributeBytes(ExifInterface.TAG_MAKER_NOTE) != null
                || metadata.getAttributeBytes(ExifInterface.TAG_XMP) != null) throw new IOException();
        try (var reader = new MediaMetadataRetriever()) {
            reader.setDataSource(file.getPath());
            if (!"1".equals(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_IMAGE_COUNT))
                    || reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != null)
                throw new IOException();
        }
    }

    // 系统的主图计数不包括深度图、透明通道和增益图，另查容器中的辅助图声明。
    private static void checkLayers(File file) throws IOException {
        boolean found = false;
        try (var in = new RandomAccessFile(file, "r")) {
            while (in.getFilePointer() < in.length()) {
                long start = in.getFilePointer();
                long size = Integer.toUnsignedLong(in.readInt());
                int box = in.readInt();
                if (size == 1) size = in.readLong();
                if (size == 0) size = in.length() - start;
                if (size < in.getFilePointer() - start || size > in.length() - start
                        || box == 0x6d6f6f76) throw new IOException();
                if (box == 0x6d657461) {
                    if (found) throw new IOException();
                    found = true;
                    if (size > 4_194_304) throw new IOException();
                    byte[] data = new byte[(int) (start + size - in.getFilePointer())];
                    in.readFully(data);
                    var properties = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
                    if (properties.contains("auxC") || properties.contains("auxl")
                            || properties.contains("tmap") || properties.contains("prof")
                            || properties.contains("rICC")) throw new IOException();
                    // HEVC 配置中的亮度和色度位深均须为 8 位。
                    int at = properties.indexOf("hvcC");
                    if (at < 0) throw new IOException();
                    while (at >= 0) {
                        if (at + 23 > data.length || ((data[at + 21] | data[at + 22]) & 7) != 0)
                            throw new IOException();
                        at = properties.indexOf("hvcC", at + 4);
                    }
                }
                in.seek(start + size);
            }
        }
        if (!found) throw new IOException();
    }

    static void encode(File original, File scratch, File result, Bitmap bitmap, long time) throws Exception {
        // 仅用小图生成标准 EXIF 段，避免把原 HEIF 的项目偏移和旧缩略图写进新容器。
        Bitmap blank = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        try (var stream = new FileOutputStream(scratch)) {
            if (!blank.compress(Bitmap.CompressFormat.JPEG, 90, stream)) throw new IOException();
        } finally {
            blank.recycle();
        }
        var source = new ExifInterface(original);
        PhotoMetadata.write(source, new ExifInterface(scratch), time);
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        byte[] exif = JpegMetadata.croppedExif(scratch, width, height);
        try (var writer = new HeifWriter.Builder(result.getPath(), width, height, HeifWriter.INPUT_MODE_BITMAP)
                .setQuality(96).setMaxImages(1).build()) {
            writer.start();
            writer.addExifData(0, exif, 0, exif.length);
            writer.addBitmap(bitmap);
            writer.stop(30000);
        }
        PhotoMetadata.verify(source, new ExifInterface(result), time);
    }
}
