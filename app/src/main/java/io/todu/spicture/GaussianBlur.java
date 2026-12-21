package io.todu.spicture;

import android.graphics.*;

/** 先按模糊半径缩小采样图，再分两次做一维高斯卷积。只在后台生成。 */
final class GaussianBlur {
    private int[] pixels = new int[0], temp = new int[0];

    // 每个编辑会话串行使用自己的缓冲区，导出任务另建实例。
    Bitmap create(Bitmap source, int level, boolean export, java.util.function.BooleanSupplier stopped) {
        if (stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
        int width = source.getWidth(), height = source.getHeight();
        float scale = Math.min(1f, (export ? Math.min(2048f, 4800f / level) : Math.min(640f, 2400f / level)) / Math.max(width, height));
        int w = Math.max(1, Math.round(width * scale));
        int h = Math.max(1, Math.round(height * scale));
        Bitmap result = EditedPhoto.surface(source, w, h);
        try {
            filter(source, result, w, h, level, stopped);
            return result;
        } catch (RuntimeException | OutOfMemoryError failure) {
            result.recycle();
            throw failure;
        }
    }

    private void filter(Bitmap source, Bitmap result, int w, int h, int level,
            java.util.function.BooleanSupplier stopped) {
        new Canvas(result).drawBitmap(source, null, new Rect(0, 0, w, h),
                new Paint(Paint.FILTER_BITMAP_FLAG));
        float sigma = Math.max(.55f, Math.max(w, h) * level / 800f);
        int radius = (int) Math.ceil(3 * sigma);
        float[] kernel = new float[2 * radius + 1];
        float total = 0;
        for (int i = -radius; i <= radius; i++)
            total += kernel[i + radius] = (float) Math.exp(-i * i / (2 * sigma * sigma));
        for (int i = 0; i < kernel.length; i++) kernel[i] /= total;
        int count = result.getByteCount() / 4;
        if (pixels.length < count || temp.length < count) {
            pixels = new int[count];
            temp = new int[count];
        }
        // 直接处理预乘透明度的原始通道，避免 getPixels 将广色域转换成 sRGB。
        result.copyPixelsToBuffer(java.nio.IntBuffer.wrap(pixels));
        pass(pixels, temp, w, h, result.getRowBytes() / 4, h, kernel, stopped);
        pass(temp, pixels, h, w, h, result.getRowBytes() / 4, kernel, stopped);
        result.copyPixelsFromBuffer(java.nio.IntBuffer.wrap(pixels));
    }

    // 写入时转置，第二遍仍按行读取。
    private static void pass(int[] src, int[] dest, int w, int h, int stride, int outStride,
            float[] kernel, java.util.function.BooleanSupplier stopped) {
        for (int y = 0; y < h; y++) {
            if ((y & 15) == 0 && stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            for (int x = 0; x < w; x++) {
                float a = 0, r = 0, g = 0, b = 0;
                for (int i = 0; i < kernel.length; i++) {
                    int col = Math.min(w - 1, Math.max(0, x + i - kernel.length / 2));
                    int pixel = src[y * stride + col];
                    float weight = kernel[i];
                    a += Color.alpha(pixel) * weight;
                    r += Color.red(pixel) * weight;
                    g += Color.green(pixel) * weight;
                    b += Color.blue(pixel) * weight;
                }
                dest[x * outStride + y] = Color.argb(Math.round(a),
                        Math.round(r), Math.round(g), Math.round(b));
            }
        }
    }
}
