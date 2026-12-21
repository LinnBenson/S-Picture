package io.todu.spicture;

import android.graphics.Matrix;
import android.graphics.RectF;

/** 裁切框使用转正后的相对坐标，预览和原图共用同一组透视参数。 */
final class PhotoTransform {
    final PhotoMarks marks = new PhotoMarks();
    int turns, vertical, horizontal, tenths;
    final RectF crop = new RectF(0, 0, 1, 1);

    PhotoTransform() {}

    // 保存线程使用单独的绘制状态，避免与预览共用画笔和矩阵。
    PhotoTransform(PhotoTransform source) {
        turns = source.turns;
        tenths = source.tenths;
        vertical = source.vertical;
        horizontal = source.horizontal;
        crop.set(source.crop);
        marks.copyFrom(source.marks);
    }

    boolean sideways() {
        return (turns & 1) != 0;
    }

    void rotate(int direction) {
        turns = (turns + direction + 4) % 4;
        int old = vertical;
        vertical = direction * horizontal;
        horizontal = -direction * old;
        if (direction > 0) crop.set(1 - crop.bottom, crop.left, 1 - crop.top, crop.right);
        else crop.set(crop.top, 1 - crop.right, crop.bottom, 1 - crop.left);
    }

    boolean hasCrop() {
        return crop.width() < .99999f || crop.height() < .99999f;
    }

    boolean changed() {
        return marks.changed() || tenths != 0 || turns != 0 || vertical != 0 || horizontal != 0
                || hasCrop();
    }

    void reset() {
        marks.clear();
        turns = vertical = horizontal = tenths = 0;
        crop.set(0, 0, 1, 1);
    }

    // 将原图内的四边形映射为矩形，避免校正后产生空白三角区。
    Matrix matrix(int width, int height, RectF dest) {
        float top = Math.max(vertical, 0) * .003f;
        float bottom = Math.max(-vertical, 0) * .003f;
        float left = Math.max(horizontal, 0) * .003f;
        float right = Math.max(-horizontal, 0) * .003f;
        float[] points = {top, left, 1 - top, right, 1 - bottom, 1 - right, bottom, 1 - left};
        for (int i = 0; i < points.length; i += 2) {
            float x = points[i], y = points[i + 1];
            for (int j = 0; j < turns; j++) {
                float prev = x;
                x = y;
                y = 1 - prev;
            }
            points[i] = x * width;
            points[i + 1] = y * height;
        }
        float[] corners = {dest.left, dest.top, dest.right, dest.top,
                dest.right, dest.bottom, dest.left, dest.bottom};
        Matrix matrix = new Matrix();
        if (!matrix.setPolyToPoly(points, 0, corners, 0, 4)) throw new IllegalStateException();
        if (tenths != 0) straighten(matrix, dest);
        return matrix;
    }

    // 反向旋转目标矩形，取其外接框相对原宽高的较大倍率，四角都落在校正后的图像内。
    private void straighten(Matrix matrix, RectF dest) {
        float degrees = tenths / 10f;
        double radians = Math.toRadians(Math.abs(degrees));
        float aspect = dest.width() / dest.height();
        float scale = (float) (Math.cos(radians) + Math.sin(radians) * Math.max(aspect, 1f / aspect));
        float x = dest.centerX(), y = dest.centerY();
        matrix.postRotate(degrees, x, y);
        matrix.postScale(Math.nextUp(scale), Math.nextUp(scale), x, y);
    }
}
