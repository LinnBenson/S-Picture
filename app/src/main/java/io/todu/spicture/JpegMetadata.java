package io.todu.spicture;


import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** 保留原 JPEG 的 EXIF、厂商字段及 XMP，只更新与裁切和新视频直接相关的值。 */
final class JpegMetadata {
    private static final String XMP = "http://ns.adobe.com/xap/1.0/\0";
    private static final Pattern CLIP = Pattern.compile("<Container:Item\\s[^>]*>");
    private static final Pattern LENGTH = Pattern.compile("(Item:Length=[\"'])\\d+");
    private static final Pattern OFFSET = Pattern.compile("(MicroVideoOffset=[\"'])\\d+");

    static boolean isExif(byte[] data) {
        return data.length >= 6 && data[0] == 'E' && data[1] == 'x' && data[2] == 'i'
                && data[3] == 'f' && data[4] == 0 && data[5] == 0;
    }

    // 实况和增益图由新文件重新生成，只取原片的 EXIF 段，避免借用旧的 XMP 和 MPF。
    static byte[] croppedExif(File source, int width, int height) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(new FileInputStream(source)))) {
            if (in.readUnsignedShort() != 0xffd8) throw new IOException();
            while (true) {
                int marker = in.readUnsignedShort();
                if (marker == 0xffda || marker == 0xffd9 || (marker & 0xff00) != 0xff00)
                    throw new IOException();
                int length = in.readUnsignedShort() - 2;
                if (length < 0) throw new IOException();
                if (marker != 0xffe1) {
                    if (in.skipBytes(length) != length) throw new EOFException();
                    continue;
                }
                byte[] data = new byte[length];
                in.readFully(data);
                if (!isExif(data)) continue;
                patchExif(data, width, height);
                return data;
            }
        }
    }

    static void write(File source, DataOutputStream out, int width, int height, long length, boolean hasCaptureDate)
            throws IOException {
        boolean exif = false, xmp = false;
        try (var input = new DataInputStream(new BufferedInputStream(new FileInputStream(source)))) {
            if (input.readUnsignedShort() != 0xffd8) throw new IOException();
            for (;;) {
                int marker = input.readUnsignedShort();
                if (marker == 0xffda) break;
                if ((marker & 0xff00) != 0xff00 || marker == 0xffd9) throw new IOException();
                int size = input.readUnsignedShort() - 2;
                if (size < 0) throw new IOException();
                byte[] data = new byte[size];
                input.readFully(data);
                if (marker < 0xffe0 || marker > 0xffef && marker != 0xfffe) continue;
                if (marker == 0xffe0) continue;
                String prefix = new String(data, 0, Math.min(40, size), StandardCharsets.US_ASCII);
                if (marker == 0xffe1 && isExif(data)) {
                    if (exif) throw new IOException();
                    if (!hasCaptureDate) continue;
                    patchExif(data, width, height);
                    exif = true;
                } else if (marker == 0xffe1 && prefix.startsWith(XMP)) {
                    if (xmp) throw new IOException();
                    if (length > 0) data = updateLength(data, length);
                    else {
                        String text = new String(data, StandardCharsets.UTF_8);
                        if (text.contains("MotionPhoto") || text.contains("MicroVideo")
                                || text.contains("GainMap")) throw new IOException();
                    }
                    data = updateDimensions(data, width, height);
                    xmp = true;
                } else if (prefix.startsWith("MPF")
                        || prefix.startsWith("ICC_PROFILE")
                        && !new String(data, StandardCharsets.ISO_8859_1).contains("sRGB")
                        || prefix.startsWith("http://ns.adobe.com/xmp/extension")) {
                    // 多图偏移、扩展元数据及特殊色彩配置无法原样复用，拒绝覆盖。
                    throw new IOException();
                }
                if (data.length > 65533) throw new IOException();
                out.writeShort(marker);
                out.writeShort(data.length + 2);
                out.write(data);
            }
        }
        if (length > 0 && !xmp || exif != hasCaptureDate) throw new IOException();
    }

    // XMP 中同一字段可能写成属性或元素，仅修改已有的数值，不改动描述和版权文本。
    private static byte[] updateDimensions(byte[] data, int width, int height) throws IOException {
        String text = new String(data, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(data, text.getBytes(StandardCharsets.UTF_8))) throw new IOException();
        text = dimension(text, "tiff:ImageWidth|exif:PixelXDimension", width);
        text = dimension(text, "tiff:ImageLength|exif:PixelYDimension", height);
        return dimension(text, "tiff:Orientation", 1).getBytes(StandardCharsets.UTF_8);
    }

    private static String dimension(String text, String names, int value) {
        String field = "(?:" + names + ")";
        return text.replaceAll("(\\s" + field + "\\s*=\\s*[\"'])\\d+(?=[\"'])", "$1" + value)
                .replaceAll("(<" + field + ">\\s*)\\d+(?=\\s*</" + field + ">)", "$1" + value);
    }

    private static byte[] updateLength(byte[] original, long size) throws IOException {
        String text = new String(original, StandardCharsets.UTF_8);
        if (text.contains("GainMap") || text.contains("Item:Padding=")
                && !text.matches("(?s).*Item:Padding=[\"']0[\"'].*")) throw new IOException();
        var items = CLIP.matcher(text);
        boolean updated = false;
        while (items.find()) {
            String item = items.group();
            if (!item.contains("MotionPhoto") || !item.contains("video/mp4")) continue;
            var length = LENGTH.matcher(item);
            if (!length.find()) throw new IOException();
            text = text.substring(0, items.start() + length.end(1)) + size
                    + text.substring(items.start() + length.end());
            updated = true;
            break;
        }
        var legacy = OFFSET.matcher(text);
        if (legacy.find())
            text = text.substring(0, legacy.end(1)) + size + text.substring(legacy.end());
        else if (!updated) throw new IOException();
        return text.getBytes(StandardCharsets.UTF_8);
    }

    // 原地更新固定长度字段，GPS、MakerNote 等私有数据及其相对偏移保持不变。
    private static void patchExif(byte[] segment, int width, int height)
            throws IOException {
        ByteBuffer data = ByteBuffer.wrap(segment, 6, segment.length - 6).slice();
        if (data.getShort(0) == 0x4949) data.order(ByteOrder.LITTLE_ENDIAN);
        else if (data.getShort(0) != 0x4d4d) throw new IOException();
        if (data.getShort(2) != 42) throw new IOException();
        int first = data.getInt(4);
        int sub = patchDirectory(data, first, width, height);
        if (sub != 0) patchDirectory(data, sub, width, height);
        // 断开缩略图目录，并清掉旧 JPEG 的像素，防止裁掉的内容仍可从文件提取。
        int next = first + 2 + 12 * (data.getShort(first) & 0xffff);
        int thumbnail = data.getInt(next);
        if (thumbnail != 0) clearThumbnail(data, thumbnail);
        data.putInt(next, 0);
    }

    private static void clearThumbnail(ByteBuffer data, int pos) throws IOException {
        if (pos < 8 || pos > data.limit() - 2) throw new IOException();
        int count = Short.toUnsignedInt(data.getShort(pos));
        if (count > (data.limit() - pos - 2) / 12) throw new IOException();
        int offset = 0, length = 0;
        for (int i = 0; i < count; i++) {
            int at = pos + 2 + 12 * i;
            int tag = Short.toUnsignedInt(data.getShort(at));
            if (tag != 0x201 && tag != 0x202) continue;
            int value = data.getShort(at + 2) == 3
                    ? Short.toUnsignedInt(data.getShort(at + 8)) : data.getInt(at + 8);
            if (tag == 0x201) offset = value;
            else length = value;
        }
        if (offset == 0 && length == 0) return;
        if (offset < 8 || length < 2 || offset > data.limit() - length
                || data.get(offset) != (byte) 0xff || data.get(offset + 1) != (byte) 0xd8)
            throw new IOException();
        int start = data.arrayOffset() + offset;
        java.util.Arrays.fill(data.array(), start, start + length, (byte) 0);
    }

    private static int patchDirectory(ByteBuffer data, int pos, int width, int height)
            throws IOException {
        if (pos < 8) throw new IOException();
        int count = data.getShort(pos) & 0xffff;
        int sub = 0;
        for (int i = 0; i < count; i++) {
            int at = pos + 2 + i*12;
            int tag = data.getShort(at) & 0xffff;
            if (tag == 0x8769) sub = data.getInt(at + 8);
            int value = switch (tag) {
                case 0x112 -> 1;
                case 0x100, 0xa002 -> width;
                case 0x101, 0xa003 -> height;
                default -> 0;
            };
            if (value == 0) continue;
            if (data.getInt(at + 4) != 1) throw new IOException();
            int type = data.getShort(at + 2);
            if (type == 3 && value <= 65535) data.putShort(at + 8, (short) value);
            else if (type == 4) data.putInt(at + 8, value);
            else throw new IOException();
        }
        return sub;
    }
}
