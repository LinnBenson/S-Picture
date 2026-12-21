package io.todu.spicture;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** 苹果照片的厂商目录第 17 项和 QuickTime 内容标识共同确定一对实况资源。 */
final class LivePairId {
    private static final Pattern UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}");

    static String photo(InputStream in) throws IOException {
        byte[] head = new byte[256 * 1024];
        int length = 0;
        while (length < head.length) {
            int n = in.read(head, length, head.length - length);
            if (n <= 0) break;
            length += n;
        }
        return photo(head, length);
    }

    static String photo(byte[] head, int length) {
        var data = ByteBuffer.wrap(head, 0, length);
        for (int p = 0; p <= length - 16; p++) {
            if (head[p] != 'A' || data.getLong(p) != 0x4170706c6520694fL
                    || head[p + 8] != 'S' || head[p + 9] != 0) continue;
            var note = data.duplicate();
            if (head[p + 12] == 'I' && head[p + 13] == 'I') note.order(ByteOrder.LITTLE_ENDIAN);
            else if (head[p + 12] != 'M' || head[p + 13] != 'M') continue;
            int count = Short.toUnsignedInt(note.getShort(p + 14));
            if (count > (length - p - 16) / 12) continue;
            for (int i = 0; i < count; i++) {
                int at = p + 16 + i * 12;
                if (note.getShort(at) != 17 || note.getShort(at + 2) != 2 || note.getInt(at + 4) < 36)
                    continue;
                int offset = note.getInt(at + 8);
                if (offset < 0 || offset > length - p - 36) continue;
                String id = new String(head, p + offset, 36, StandardCharsets.US_ASCII);
                if (UUID.matcher(id).matches()) return id;
            }
        }
        return null;
    }

    interface Reader {
        int read(long position, byte[] data, int offset, int count) throws IOException;
    }

    // 直接跳过 mdat，避免读取整段视频，也不会误用媒体数据中残留的旧索引。
    static String movie(Reader reader, long length) throws IOException {
        byte[] header = new byte[16];
        long pos = 0;
        for (int i = 0; i < 128 && length - pos >= 16; i++) {
            read(reader, pos, header);
            var box = ByteBuffer.wrap(header);
            long size = Integer.toUnsignedLong(box.getInt());
            int kind = box.getInt();
            if (size == 1) size = box.getLong();
            if (size < 8 || size > length - pos) break;
            if (kind == 0x6d6f6f76 && size <= 4 * 1024 * 1024) {
                byte[] index = new byte[(int) size];
                read(reader, pos, index);
                return identifier(index);
            }
            pos += size;
        }
        return null;
    }

    // keys 的序号从 1 开始。只读取 ilst 中对应的值，避免错把其他 UUID 当成配对标识。
    private static String identifier(byte[] index) {
        String text = new String(index, StandardCharsets.ISO_8859_1);
        int key = text.indexOf("mdtacom.apple.quicktime.content.identifier");
        if (key < 0 || !text.contains("com.apple.quicktime.still-image-time")) return null;
        int table = text.lastIndexOf("keys", key);
        if (table < 4 || table + 12 > key) return null;
        var data = ByteBuffer.wrap(index);
        int number = 1;
        int p = table + 12;
        while (p < key - 4) {
            int size = data.getInt(p);
            if (size < 8 || size > key - p) return null;
            p += size;
            number++;
        }
        if (p != key - 4) return null;
        int list = text.indexOf("ilst", key);
        if (list < 4) return null;
        int length = data.getInt(list - 4);
        if (length < 8 || length > index.length - list + 4) return null;
        int end = list - 4 + length;
        for (int at = list + 4; at <= end - 8;) {
            int size = data.getInt(at);
            if (size < 8 || size > end - at) return null;
            if (data.getInt(at + 4) == number && size >= 60 && text.startsWith("data", at + 12)) {
                String id = text.substring(at + 24, at + 60);
                return UUID.matcher(id).matches() ? id : null;
            }
            at += size;
        }
        return null;
    }

    private static void read(Reader reader, long position, byte[] bytes) throws IOException {
        for (int done = 0; done < bytes.length;) {
            int n = reader.read(position + done, bytes, done, bytes.length - done);
            if (n <= 0) throw new EOFException();
            done += n;
        }
    }
}
