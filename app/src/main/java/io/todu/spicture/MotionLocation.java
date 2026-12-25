package io.todu.spicture;

import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** 保留原视频的 ISO 6709 文本，避免经纬度经过单精度浮点数往返。 */
final class MotionLocation {
    private static final Pattern POINT = Pattern.compile(
            "([+-]\\d{1,2}(?:\\.\\d+)?)([+-]\\d{1,3}(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)?/?");

    static boolean same(String before, String after) {
        if (after == null) return false;
        if (before.equals(after)) return true;
        var a = POINT.matcher(before.trim());
        var b = POINT.matcher(after.trim());
        if (!a.matches() || !b.matches()) return false;
        for (int i = 1; i <= 3; i++) {
            if (a.group(i) == null || b.group(i) == null) return a.group(i) == b.group(i);
            var x = new BigDecimal(a.group(i));
            var y = new BigDecimal(b.group(i));
            // 只接受较低精度确实能表示的舍入结果，不给同精度坐标额外误差。
            int scale = Math.max(i == 3 ? 2 : 4, Math.min(x.scale(), y.scale()));
            if (x.setScale(scale, RoundingMode.HALF_UP).compareTo(y.setScale(scale, RoundingMode.HALF_UP)) != 0)
                return false;
        }
        return true;
    }

    // 只修改本次生成、索引位于文件尾部的 MP4，媒体数据及所有采样偏移保持不动。
    static void restore(File file, String location) throws IOException {
        byte[] bytes = location.getBytes(StandardCharsets.US_ASCII);
        if (bytes.length > 127 || !location.equals(new String(bytes, StandardCharsets.US_ASCII)))
            throw new IOException();
        try (var out = new RandomAccessFile(file, "rw")) {
            long end = out.length();
            long movie = find(out, 0, end, 0x6d6f6f76);
            if (movie < 0 || end - movie > 8_388_608) throw new IOException();
            out.seek(movie);
            if (out.readInt() != end - movie) throw new IOException();
            long user = find(out, movie + 8, end, 0x75647461);
            int size = 8;
            long insert = end;
            if (user >= 0) {
                out.seek(user);
                size = out.readInt();
                insert = user + size;
                if (size < 8 || find(out, user + 8, insert, 0xa978797a) >= 0) throw new IOException();
            } else user = end;
            byte[] tail = new byte[(int) (end - insert)];
            out.seek(insert);
            out.readFully(tail);
            int length = 12 + bytes.length;
            out.seek(user);
            out.writeInt(size + length);
            out.writeInt(0x75647461);
            out.seek(user + size);
            out.writeInt(length);
            out.writeInt(0xa978797a);
            out.writeShort(bytes.length);
            out.writeShort(0x15c7);
            out.write(bytes);
            out.write(tail);
            out.seek(movie);
            out.writeInt((int) (out.length() - movie));
        }
    }

    private static long find(RandomAccessFile file, long start, long end, int type) throws IOException {
        for (long pos = start; pos < end;) {
            file.seek(pos);
            long size = Integer.toUnsignedLong(file.readInt());
            int name = file.readInt();
            boolean large = size == 1;
            if (large) size = file.readLong();
            if (size < (large ? 16 : 8) || size > end - pos) throw new IOException();
            if (name == type) {
                if (large) throw new IOException();
                return pos;
            }
            pos += size;
        }
        return -1;
    }
}
