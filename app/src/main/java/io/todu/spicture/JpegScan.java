package io.todu.spicture;

/** 只识别渐进式 JPEG 的首轮完整扫描。跳过 EXIF 等段内可能存在的另一张 JPEG。 */
final class JpegScan {
    private static int word(byte[] data, int offset) {
        return ((data[offset] & 255) << 8) | (data[offset + 1] & 255);
    }

    static int start(byte[] data) {
        if (data.length < 4 || word(data, 0) != 0xffd8) return -1;
        int components = 0;
        for (int i = 2; i + 4 <= data.length;) {
            if (data[i++] != -1) return -1;
            int marker = data[i++] & 255;
            int length = word(data, i);
            if (length < 2 || i + length > data.length) return -1;
            if (marker == 0xc0) return -1;
            if (marker == 0xc2 && length >= 8) components = data[i + 7] & 255;
            if (marker == 0xda) {
                // 首轮只有亮度分量时，继续显示原缩略图，避免先闪出灰度图片。
                return components > 0 && length >= 6 && (data[i + 2] & 255) == components
                        ? i + length : -1;
            }
            i += length;
        }
        return -1;
    }

    static int end(byte[] data, int start, int used) {
        if (start < 0) return -1;
        for (int i = start; i + 1 < used; i++) {
            if (data[i] != -1) continue;
            int marker = data[i + 1] & 255;
            if (marker == 0 || marker == 255 || (marker >= 0xd0 && marker <= 0xd7)) continue;
            return i;
        }
        return -1;
    }
}
