package io.todu.spicture;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;

/** 仅从同一个 XMP 实况条目取长度。HDR 增益图和主图也可能声明自己的长度。 */
final class MotionRange {
    private static final Pattern ITEM = Pattern.compile("<Container:Item\\s[^>]*>");
    private static final Pattern LENGTH = Pattern.compile("Item:Length=[\"'](\\d+)[\"']");
    private static final Pattern LEGACY = Pattern.compile("MicroVideoOffset=[\"'](\\d+)[\"']");
    private static final ThreadLocal<byte[]> HEAD = ThreadLocal.withInitial(() -> new byte[65536]);

    // 同一次识别共用文件头，按实际读取长度解析，避免读到线程上次留下的内容。
    static byte[] header() {
        return HEAD.get();
    }

    static long read(InputStream stream, long size) throws IOException {
        return read(stream, size, HEAD.get());
    }

    // 成品可能同时包含接近 64 KiB 的厂商 EXIF 和独立的实况 XMP。
    static long readExport(InputStream stream, long size) throws IOException {
        return read(stream, size, new byte[160 * 1024]);
    }

    private static long read(InputStream stream, long size, byte[] head) throws IOException {
        return parse(stream, size, head, readHeader(stream, head));
    }

    static int readHeader(InputStream stream, byte[] head) throws IOException {
        int n = 0;
        while (n < head.length) {
            int count = stream.read(head, n, head.length - n);
            if (count <= 0) break;
            n += count;
        }
        return n;
    }

    static long parse(InputStream stream, long size, byte[] head, int n) throws IOException {
        String xml = new String(head, 0, n, StandardCharsets.ISO_8859_1);
        if (!xml.contains("MotionPhoto") && !xml.contains("MicroVideoOffset")) return -1;
        var items = ITEM.matcher(xml);
        long length = -1;
        while (items.find()) {
            String item = items.group().replace('\'', '"');
            if (!item.contains("Item:Semantic=\"MotionPhoto\"")
                    || !item.contains("Item:Mime=\"video/mp4\"")) continue;
            var value = LENGTH.matcher(item);
            if (value.find()) {
                length = Long.parseLong(value.group(1));
                break;
            }
        }
        var legacy = LEGACY.matcher(xml);
        if (length < 0 && legacy.find()) length = Long.parseLong(legacy.group(1));
        if (length < 16 || length > size - 2) return -1;
        // 裁切后视频头可能已经读入首段缓冲，跨缓冲区时继续读余下字节。
        long offset = size - length + 4;
        long skip = offset - n;
        while (skip > 0) {
            long moved = stream.skip(skip);
            if (moved <= 0) return -1;
            skip -= moved;
        }
        String marker = "ftyp";
        for (int i = 0; i < marker.length(); i++) {
            long at = offset + i;
            int value = at < n ? head[(int) at] & 255 : stream.read();
            if (value != marker.charAt(i)) return -1;
        }
        return length;
    }
}
