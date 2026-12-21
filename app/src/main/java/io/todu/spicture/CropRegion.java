package io.todu.spicture;

import android.graphics.*;
import android.net.Uri;
import androidx.exifinterface.media.ExifInterface;
import java.io.*;

/** 普通 JPEG 直接解码裁切区域，带增益图、色彩配置或方向变换的照片交给完整解码器。 */
final class CropRegion {
    static Bitmap decode(Gallery g, Uri uri, PhotoTransform edit) {
        RectF crop = edit.crop;
        if (edit.marks.changed() || edit.turns != 0 || edit.tenths != 0
                || edit.vertical != 0 || edit.horizontal != 0 || crop.width() * crop.height() > .8f)
            return null;
        try (var input = new BufferedInputStream(g.getContentResolver().openInputStream(uri))) {
            if (!plainJpeg(new DataInputStream(input))) return null;
            try (var metadata = g.getContentResolver().openInputStream(uri)) {
                var exif = new ExifInterface(metadata);
                if (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) != 1) return null;
            }
            try (var stream = g.getContentResolver().openInputStream(uri)) {
                var decoder = android.os.Build.VERSION.SDK_INT >= 31
                        ? BitmapRegionDecoder.newInstance(stream)
                        : BitmapRegionDecoder.newInstance(stream, false);
                try {
                    int w = decoder.getWidth(), h = decoder.getHeight();
                    int width = Math.max(1, Math.round(w * crop.width()));
                    int height = Math.max(1, Math.round(h * crop.height()));
                    int x = Math.min(w - width, Math.round(w * crop.left));
                    int y = Math.min(h - height, Math.round(h * crop.top));
                    return decoder.decodeRegion(new Rect(x, y, x + width, y + height), null);
                } finally {
                    decoder.recycle();
                }
            }
        } catch (IOException | RuntimeException unsupported) {
            return null;
        }
    }

    // APP2 可能包含 ICC 或 MPF，不能只解码主图。扫描到首个压缩数据段即停止。
    private static boolean plainJpeg(DataInputStream input) throws IOException {
        if (input.readUnsignedShort() != 0xffd8) return false;
        while (input.readUnsignedByte() == 0xff) {
            int marker = input.readUnsignedByte();
            if (marker == 0xda) return true;
            if (marker == 0xe2 || marker == 0xff || marker == 0xd9) return false;
            int size = input.readUnsignedShort() - 2;
            if (size < 0 || input.skipBytes(size) != size) return false;
        }
        return false;
    }
}
