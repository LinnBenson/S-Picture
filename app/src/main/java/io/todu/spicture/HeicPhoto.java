package io.todu.spicture;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.heifwriter.HeifWriter;
import java.io.*;

/** 导出单帧 HEIC。编码器不可用时停止保存，不能把 JPEG 写入 HEIC 原件。 */
final class HeicPhoto {
    static boolean supports(Media item) {
        return "image/heic".equals(item.mime) || "image/heif".equals(item.mime);
    }

    static void encode(File original, File scratch, File result, Bitmap bitmap, long time) throws Exception {
        // 仅用小图生成标准 EXIF 段，避免把原 HEIF 的项目偏移和旧缩略图写进新容器。
        Bitmap blank = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        try (var stream = new FileOutputStream(scratch)) {
            if (!blank.compress(Bitmap.CompressFormat.JPEG, 90, stream)) throw new IOException();
        } finally {
            blank.recycle();
        }
        PhotoMetadata.write(new ExifInterface(original), new ExifInterface(scratch), time);
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        byte[] exif = JpegMetadata.croppedExif(scratch, width, height);
        try (var writer = new HeifWriter.Builder(result.getPath(), width, height, HeifWriter.INPUT_MODE_BITMAP)
                .setQuality(96).setMaxImages(1).build()) {
            writer.start();
            writer.addExifData(0, exif, 0, exif.length);
            writer.addBitmap(bitmap);
            writer.stop(30000);
        }
    }
}
