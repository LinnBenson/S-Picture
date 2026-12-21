package io.todu.spicture;

import android.graphics.Bitmap;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** 只读 PSD 保存时写入的合成图，跳过色表、资源和图层数据。 */
final class PsdComposite {
    static Bitmap read(FileChannel file, int edge) throws IOException {
        ByteBuffer header = readAt(file, 0, 26);
        if (header.getShort(4) != 1) return null;
        int channels = header.getShort(12), h = header.getInt(14), w = header.getInt(18);
        int depth = header.getShort(22), mode = header.getShort(24);
        int planes = mode == 3 ? 3 : 1;
        if (channels < planes || channels > 56 || w <= 0 || h <= 0 || w > 30000 || h > 30000
                || (mode != 1 && mode != 3) || (depth != 8 && depth != 16)) return null;
        long size = file.size();
        long pos = 26;
        for (int i = 0; i < 3; i++) pos += 4 + Integer.toUnsignedLong(readAt(file, pos, 4).getInt());
        int compression = readAt(file, pos, 2).getShort();
        if (compression != 0 && compression != 1) return null;
        pos += 2;
        ByteBuffer lengths = null;
        if (compression == 1) {
            lengths = readAt(file, pos, h * planes * 2);
            pos += (long) h * channels * 2;
        }
        int step = Math.max(1, (Math.max(w, h) + edge - 1) / edge);
        int width = (w + step - 1) / step, height = (h + step - 1) / step;
        int[] pixels = new int[width * height];
        byte[] row = new byte[w * (depth / 8)];
        var packed = ByteBuffer.allocate(65536);
        for (int c = 0; c < planes; c++) {
            for (int y = 0; y < h; y++) {
                int count = lengths == null ? row.length : Short.toUnsignedInt(lengths.getShort());
                if (pos + count > size) throw new IOException();
                if (y % step == 0) {
                    packed.clear().limit(count);
                    fill(file, pos, packed);
                    if (lengths == null) packed.get(row);
                    else unpack(packed, row);
                    int index = y / step * width;
                    for (int x = 0; x < w; x += step) {
                        int sample = row[x * (depth / 8)] & 255;
                        pixels[index++] |= 0xff000000 | (planes == 1 ? sample * 0x010101 : sample << (16 - c * 8));
                    }
                }
                pos += count;
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    private static ByteBuffer readAt(FileChannel file, long position, int count) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(count);
        fill(file, position, data);
        return data;
    }

    private static void fill(FileChannel file, long position, ByteBuffer data) throws IOException {
        while (data.hasRemaining())
            if (file.read(data, position + data.position()) <= 0) throw new IOException();
        data.flip();
    }

    // PackBits 每行独立压缩，跳过不参与采样的整行。
    private static void unpack(ByteBuffer input, byte[] row) throws IOException {
        int i = 0;
        while (i < row.length && input.hasRemaining()) {
            int control = input.get();
            if (control == -128) continue;
            int count = Math.abs(control) + 1;
            if (count > row.length - i || input.remaining() < (control < 0 ? 1 : count)) throw new IOException();
            if (control < 0) java.util.Arrays.fill(row, i, i + count, input.get());
            else input.get(row, i, count);
            i += count;
        }
        if (i != row.length) throw new IOException();
    }
}
