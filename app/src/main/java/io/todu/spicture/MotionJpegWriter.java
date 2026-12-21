package io.todu.spicture;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** 同一段视频供 Android XMP 和三星 SEF 引用，不复制原片中已失效的图像偏移。 */
final class MotionJpegWriter {
    private static final int ENTRY = 36;
    private static final int INDEX = 24;
    private static final int TRAILER = 8 + ENTRY + INDEX + 8;

    static void assemble(File photo, File video, File result, boolean samsung, byte[] exif)
            throws IOException {
        long length = video.length();
        long total = length + (samsung ? TRAILER : 0);
        long offset;
        if (length < 16 || photo.length() + total + 65536 > Integer.MAX_VALUE) throw new IOException();
        try (var jpeg = new FileInputStream(photo);
                var clip = new FileInputStream(video);
                var out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(result)))) {
            if (jpeg.read() != 255 || jpeg.read() != 216) throw new IOException();
            out.writeShort(0xffd8);
            if (exif != null) {
                out.writeShort(0xffe1);
                out.writeShort(exif.length + 2);
                out.write(exif);
            }
            writePhoto(jpeg, out, total, exif != null);
            offset = out.size();
            CacheCipher.copy(clip, out);
            if (samsung) out.write(trailer((int) offset, (int) length));
        }
        // 两套索引必须指向同一视频起点，三星片段不包含尾部目录。
        try (var in = new FileInputStream(result)) {
            if (samsung) {
                var clip = SamsungMotion.find(in.getChannel(), result.length());
                if (clip == null || clip.offset() != offset || clip.length() != length) throw new IOException();
            }
            if (result.length() - offset != total || MotionRange.readExport(in, result.length()) != total)
                throw new IOException();
        }
    }

    private static final String PREFIX = "http://ns.adobe.com/xap/1.0/\0";

    // JPEG/R 已有增益图目录时将视频追加到同一个目录，不能写两份主 XMP。
    private static void writePhoto(InputStream source, DataOutputStream out, long length, boolean replacedExif)
            throws IOException {
        var in = new DataInputStream(new BufferedInputStream(source));
        String motion = xmp(length);
        boolean written = false;
        while (true) {
            int marker = in.readUnsignedShort();
            if (marker == 0xffda) {
                if (!written) writePacket(out, motion);
                out.writeShort(marker);
                CacheCipher.copy(in, out);
                return;
            }
            int size = in.readUnsignedShort() - 2;
            if (size < 0 || (marker & 0xff00) != 0xff00) throw new IOException();
            byte[] bytes = new byte[size];
            in.readFully(bytes);
            if (marker == 0xffe1) {
                if (replacedExif && JpegMetadata.isExif(bytes)) continue;
                String text = new String(bytes, StandardCharsets.UTF_8);
                if (text.startsWith(PREFIX)) {
                    if (written) throw new IOException();
                    writePacket(out, merge(text, motion));
                    written = true;
                    continue;
                }
            }
            // MPF 的偏移从自身起算，新增段必须放在它前面。
            if (!written && marker == 0xffe2 && size >= 4 && ByteBuffer.wrap(bytes).getInt() == 0x4d504600) {
                writePacket(out, motion);
                written = true;
            }
            out.writeShort(marker);
            out.writeShort(size + 2);
            out.write(bytes);
        }
    }

    private static void writePacket(DataOutputStream out, String text) throws IOException {
        byte[] packet = text.getBytes(StandardCharsets.UTF_8);
        if (packet.length > 65533) throw new IOException();
        out.writeShort(0xffe1);
        out.writeShort(packet.length + 2);
        out.write(packet);
    }

    private static String merge(String hdr, String motion) throws IOException {
        int directory = hdr.indexOf("<Container:Directory");
        int end = hdr.indexOf("</rdf:RDF>");
        if (end < 0) throw new IOException();
        int start = motion.indexOf("<rdf:Description");
        if (directory < 0)
            return hdr.substring(0, end) + motion.substring(start, motion.indexOf("</rdf:RDF>")) + hdr.substring(end);
        int seq = hdr.indexOf("</rdf:Seq>", directory);
        if (seq < 0 || seq >= end) throw new IOException();
        String flags = motion.substring(start, motion.indexOf("<Container:Directory")) + "</rdf:Description>";
        String video = motion.substring(motion.lastIndexOf("<rdf:li"), motion.indexOf("</rdf:Seq>"));
        // 部分编码器只在各自的 Item 上声明命名空间。
        video = video.replace("<Container:Item ", "<Container:Item xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\" ");
        return hdr.substring(0, seq) + video + hdr.substring(seq, end) + flags + hdr.substring(end);
    }

    // 用 MP4 的 free 盒容纳 SEF，普通播放器可以跳过整个目录。
    private static byte[] trailer(int offset, int length) {
        ByteBuffer data = ByteBuffer.allocate(TRAILER);
        data.putInt(TRAILER).putInt(0x66726565);
        data.order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0).putShort((short) 0x0a30);
        data.putInt(16).put("MotionPhoto_Data".getBytes(StandardCharsets.US_ASCII));
        data.order(ByteOrder.BIG_ENDIAN).putInt(0x6d707632).putInt(offset).putInt(length);
        data.putInt(0x53454648);
        data.order(ByteOrder.LITTLE_ENDIAN).putInt(106).putInt(1);
        data.putShort((short) 0).putShort((short) 0x0a30).putInt(ENTRY).putInt(ENTRY);
        data.putInt(INDEX).order(ByteOrder.BIG_ENDIAN).putInt(0x53454654);
        return data.array();
    }

    private static String xmp(long length) {
        String xml = """
                <x:xmpmeta xmlns:x="adobe:ns:meta/">
                <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about="" xmlns:Camera="http://ns.google.com/photos/1.0/camera/"
                  xmlns:Container="http://ns.google.com/photos/1.0/container/"
                  xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                  Camera:MotionPhoto="1" Camera:MotionPhotoVersion="1"
                  Camera:MotionPhotoPresentationTimestampUs="-1">
                <Container:Directory><rdf:Seq>
                <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/></rdf:li>
                <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="%d"/></rdf:li>
                </rdf:Seq></Container:Directory>
                </rdf:Description></rdf:RDF></x:xmpmeta>
                """;
        return PREFIX + String.format(java.util.Locale.ROOT, xml, length);
    }
}
