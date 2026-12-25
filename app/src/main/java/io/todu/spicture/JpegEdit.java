package io.todu.spicture;

import android.graphics.BitmapFactory;
import androidx.exifinterface.media.ExifInterface;
import java.io.*;

/** 仅处理单幅普通 JPEG。附加图层和特殊色彩配置交给原有解码流程。 */
final class JpegEdit {
    static {
        System.loadLibrary("picture_tiff");
    }

    record Size(int width, int height) {}

    static Size lossless(File source, File target, PhotoTransform edit) throws IOException {
        if (edit.vertical != 0 || edit.horizontal != 0 || edit.tenths != 0 || edit.marks.changed()) return null;
        try (var in = new DataInputStream(new BufferedInputStream(new FileInputStream(source)))) {
            if (!CropRegion.plainJpeg(in)) return null;
        }
        var exif = new ExifInterface(source);
        if (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) > 1) return null;
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getPath(), bounds);
        int w = edit.sideways() ? bounds.outHeight : bounds.outWidth;
        int h = edit.sideways() ? bounds.outWidth : bounds.outHeight;
        if (w <= 0 || h <= 0) return null;
        int width = Math.max(1, Math.round(w * edit.crop.width()));
        int height = Math.max(1, Math.round(h * edit.crop.height()));
        int x = Math.min(w - width, Math.round(w * edit.crop.left));
        int y = Math.min(h - height, Math.round(h * edit.crop.top));
        return write(source.getPath(), target.getPath(), edit.turns, x, y, width, height)
                ? new Size(width, height) : null;
    }

    // 对已经变大的普通 JPEG 仅重排熵编码，压缩收益不足时继续使用第一次编码的文件。
    static void compact(File photo, File scratch) {
        try {
            if (write(photo.getPath(), scratch.getPath(), 0, 0, 0, 0, 0)
                    && scratch.length() < photo.length()) scratch.renameTo(photo);
        } finally {
            scratch.delete();
        }
    }

    private static native boolean write(String source, String target, int turns,
            int x, int y, int width, int height);
}
