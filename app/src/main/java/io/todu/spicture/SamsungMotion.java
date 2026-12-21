package io.todu.spicture;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/** 三星 SEF 目录位于照片末尾，视频后面还可能有其他附加数据。 */
record SamsungMotion(long offset, long length) {
    private static final byte[] NAME = "MotionPhoto_Data".getBytes(StandardCharsets.US_ASCII);

    static SamsungMotion find(FileChannel file, long size) throws IOException {
        if (size < 32) return null;
        ByteBuffer end = read(file, size - 8, 8);
        if (end.getInt(4) != 0x53454654) return null; // SEFT
        int bytes = end.order(ByteOrder.LITTLE_ENDIAN).getInt(0);
        if (bytes < 24 || bytes > 65536 || bytes > size - 8) return null;
        long base = size - 8 - bytes;
        ByteBuffer index = read(file, base, bytes);
        if (index.getInt(0) != 0x53454648) return null; // SEFH
        int count = index.order(ByteOrder.LITTLE_ENDIAN).getInt(8);
        if (count <= 0 || count > (bytes - 12) / 12) return null;
        for (int i = 0; i < count; i++) {
            int at = 12 + 12 * i;
            if (index.getShort(at + 2) != 0x0a30) continue;
            long start = base - Integer.toUnsignedLong(index.getInt(at + 4));
            long length = Integer.toUnsignedLong(index.getInt(at + 8));
            if (start < 2 || length < 36 || length > base - start) continue;
            ByteBuffer entry = read(file, start, 36);
            if (entry.order(ByteOrder.LITTLE_ENDIAN).getInt(4) != NAME.length) continue;
            for (int j = 0; j < NAME.length; j++)
                if (entry.get(8 + j) != NAME[j]) return null;
            long offset = start + 24;
            length -= 24;
            // 新版 mpv2 用大端绝对位置和长度引用独立片段，旧版直接内嵌 MP4。
            if (entry.order(ByteOrder.BIG_ENDIAN).getInt(24) == 0x6d707632) {
                offset = Integer.toUnsignedLong(entry.getInt(28));
                length = Integer.toUnsignedLong(entry.getInt(32));
            }
            if (offset < 2 || length < 16 || length > base - offset) return null;
            if (read(file, offset, 8).getInt(4) == 0x66747970)
                return new SamsungMotion(offset, length);
        }
        return null;
    }

    // 定位读取不改变输入流游标，未命中时仍能直接解析文件头的 XMP。
    private static ByteBuffer read(FileChannel file, long offset, int size) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(size);
        while (data.hasRemaining())
            if (file.read(data, offset + data.position()) <= 0) throw new IOException();
        return data;
    }
}
