package io.todu.spicture;

import android.graphics.Bitmap;

import java.io.IOException;
import java.io.OutputStream;
import java.util.function.BooleanSupplier;

/** 网络缩略图以无损编码的实际字节数为准，超过上限才采用有损 WebP。 */
final class PreviewEncoding extends OutputStream {
    private static final int LIMIT = 256 * 1024;
    private final byte[] data = new byte[LIMIT];
    private int size;

    static boolean write(Bitmap bitmap, long originalSize, OutputStream output,
            BooleanSupplier cancelled) throws IOException {
        if (originalSize <= LIMIT)
            return bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
        var probe = new PreviewEncoding();
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, probe) || cancelled.getAsBoolean())
            return false;
        if (probe.size <= LIMIT) {
            output.write(probe.data, 0, probe.size);
            return true;
        }
        // 透明区域仍保留 alpha 通道，缩略图不会被填上黑底。
        return bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 95, output);
    }

    // 超过阈值后只保留溢出标志，避免让高分辨率预览撑大缓冲区。
    @Override public void write(byte[] bytes, int offset, int length) {
        if (length > LIMIT - size) {
            size = LIMIT + 1;
            return;
        }
        System.arraycopy(bytes, offset, data, size, length);
        size += length;
    }

    @Override public void write(int value) {
        if (size < LIMIT) data[size++] = (byte) value;
        else size = LIMIT + 1;
    }
}
