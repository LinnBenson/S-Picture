package io.todu.spicture;

import java.io.*;

/** 只开放原片中的 MP4 范围，避免把三星视频后的其他 SEF 数据写入成品。 */
final class MotionClipInput extends InputStream {
    private final FileInputStream source;
    private long remaining;

    // 原文件由调用方关闭。保存前重新核对索引，防止预览期间文件被替换。
    MotionClipInput(FileInputStream source, long size, long length, long samsungOffset) throws IOException {
        this.source = source;
        var channel = source.getChannel();
        if (channel.size() != size || length < 16 || length >= size) throw new IOException();
        long offset;
        if (samsungOffset >= 0) {
            var clip = SamsungMotion.find(channel, size);
            if (clip == null || clip.offset() != samsungOffset || clip.length() != length)
                throw new IOException();
            offset = clip.offset();
        } else {
            channel.position(0);
            if (MotionRange.readExport(source, size) != length) throw new IOException();
            offset = size - length;
        }
        channel.position(offset);
        remaining = length;
    }

    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (remaining == 0) return -1;
        int count = source.read(buffer, offset, (int) Math.min(length, remaining));
        if (count < 0) throw new EOFException();
        remaining -= count;
        return count;
    }

    @Override public int read() throws IOException {
        if (remaining == 0) return -1;
        int value = source.read();
        if (value < 0) throw new EOFException();
        remaining--;
        return value;
    }
}
