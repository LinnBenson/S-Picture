package io.todu.spicture;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

/** 覆盖前排除动态帧、附加视频和无法安全迁移的扩展数据。 */
final class StaticPhoto {
    static void check(File original, String mime) throws IOException {
        try (var in = new RandomAccessFile(original, "r")) {
            if (mime.equals("image/jpeg")) {
                if (in.readUnsignedShort() != 0xffd8) throw new IOException();
                in.seek(in.length() - 2);
                if (in.readUnsignedShort() != 0xffd9) throw new IOException();
            } else if (mime.equals("image/png")) {
                png(in, null);
            } else {
                webp(in);
            }
        }
    }

    private static void webp(RandomAccessFile in) throws IOException {
        if (in.readInt() != 0x52494646 || Integer.reverseBytes(in.readInt()) + 8L != in.length()
                || in.readInt() != 0x57454250) throw new IOException();
        while (in.getFilePointer() < in.length()) {
            int tag = in.readInt();
            int size = Integer.reverseBytes(in.readInt());
            long end = in.getFilePointer() + size + (size & 1);
            if (size < 0 || end > in.length()) throw new IOException();
            switch (tag) {
                case 0x56503858 -> { // VP8X
                    if (size != 10 || (in.readUnsignedByte() & 2) != 0) throw new IOException();
                }
                case 0x56503820, 0x5650384c, 0x414c5048, 0x45584946 -> { } // VP8、VP8L、透明度、EXIF
                default -> throw new IOException();
            }
            in.seek(end);
        }
    }

    // 文本块可能包含版权或位置，逐块复制并保留原校验码。
    private static void png(RandomAccessFile in, RandomAccessFile out) throws IOException {
        if (in.readLong() != 0x89504e470d0a1a0aL) throw new IOException();
        byte[] buffer = out == null ? null : new byte[8192];
        while (true) {
            int size = in.readInt();
            int tag = in.readInt();
            long end = in.getFilePointer() + size + 4L;
            if (size < 0 || end > in.length()) throw new IOException();
            switch (tag) {
                case 0x49454e44 -> { // IEND
                    if (size != 0 || end != in.length()) throw new IOException();
                    return;
                }
                case 0x6163544c, 0x6663544c, 0x66644154, 0x69434350 -> throw new IOException();
                case 0x74455874, 0x69545874, 0x7a545874 -> {
                    if (out != null) {
                        out.writeInt(size);
                        out.writeInt(tag);
                        while (in.getFilePointer() < end) {
                            int n = (int) Math.min(buffer.length, end - in.getFilePointer());
                            in.readFully(buffer, 0, n);
                            out.write(buffer, 0, n);
                        }
                    }
                }
            }
            in.seek(end);
        }
    }

    static void encode(File original, File result, Bitmap bitmap, Media item) throws IOException {
        boolean png = item.mime.equals("image/png");
        var format = png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.WEBP_LOSSLESS;
        try (var stream = new FileOutputStream(result)) {
            if (!bitmap.compress(format, 100, stream)) throw new IOException();
        }
        var source = new ExifInterface(original);
        PhotoMetadata.rebuild(source, new ExifInterface(result), item.time);
        if (png) {
            try (var in = new RandomAccessFile(original, "r");
                    var out = new RandomAccessFile(result, "rw")) {
                out.seek(out.length() - 12);
                if (out.readLong() != 0x49454e44L) throw new IOException();
                int crc = out.readInt();
                out.seek(out.length() - 12);
                png(in, out);
                out.writeLong(0x49454e44L);
                out.writeInt(crc);
            }
        }
        PhotoMetadata.verify(source, new ExifInterface(result), item.time);
    }
}
