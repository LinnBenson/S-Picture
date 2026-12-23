package io.todu.spicture;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;

import androidx.exifinterface.media.ExifInterface;

import java.io.IOException;

/** 超大静态图只补读视口附近的原图像素，拖动期间其余部分继续显示适屏图。 */
final class ZoomRegion extends BitmapDrawable {
    private final Bitmap tile;
    private final RectF area;
    private final RectF destination = new RectF();
    private final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);

    private ZoomRegion(Gallery g, Bitmap base, Bitmap tile, RectF area) {
        super(g.getResources(), base);
        this.tile = tile;
        this.area = area;
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        destination.set(bounds.left + area.left * bounds.width(), bounds.top + area.top * bounds.height(),
                bounds.left + area.right * bounds.width(), bounds.top + area.bottom * bounds.height());
        // 透明 PNG 的局部不能和底图叠加，否则半透明边缘会变深。
        int save = canvas.save();
        canvas.clipOutRect(destination);
        super.draw(canvas);
        canvas.restoreToCount(save);
        canvas.drawBitmap(tile, null, destination, filter);
    }

    // 窗口以图片中心缩放，再平移。归一化后不依赖预览图的取整尺寸。
    static RectF visible(Viewer viewer, float width, float height) {
        var layer = viewer.mediaLayer;
        float x = .5f - layer.getTranslationX() / width;
        float y = .5f - layer.getTranslationY() / height;
        float dx = layer.getWidth() / (2 * width), dy = layer.getHeight() / (2 * height);
        return new RectF(Math.max(0, x - dx), Math.max(0, y - dy),
                Math.min(1, x + dx), Math.min(1, y + dy));
    }

    boolean covers(RectF visible, float width, float height) {
        return area.contains(visible) && (tile.getWidth() >= width * area.width() - 1
                && tile.getHeight() >= height * area.height() - 1);
    }

    static ZoomRegion read(Gallery g, Uri uri, Bitmap base, RectF visible, long pixels) {
        var resolver = g.getContentResolver();
        try {
            // 区域解码器忽略 EXIF 方向，此时沿用系统解码的整图。
            try (var input = resolver.openInputStream(uri)) {
                if (input == null || new ExifInterface(input).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, 1) > 1) return null;
            }
            try (var input = resolver.openInputStream(uri)) {
                if (input == null) return null;
                BitmapRegionDecoder decoder = Build.VERSION.SDK_INT >= 31
                        ? BitmapRegionDecoder.newInstance(input)
                        : BitmapRegionDecoder.newInstance(input, false);
                try {
                    return readTile(g, decoder, base, visible, pixels);
                } finally {
                    decoder.recycle();
                }
            }
        } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
            return null;
        }
    }

    private static ZoomRegion readTile(Gallery g, BitmapRegionDecoder decoder, Bitmap base,
                                       RectF visible, long pixels) {
        int w = decoder.getWidth(), h = decoder.getHeight();
        // 多读少量边缘，短距离拖动时复用同一块位图。
        visible.inset(-visible.width() * .08f, -visible.height() * .08f);
        Rect crop = new Rect(Math.max(0, (int) (visible.left * w)), Math.max(0, (int) (visible.top * h)),
                Math.min(w, (int) Math.ceil(visible.right * w)), Math.min(h, (int) Math.ceil(visible.bottom * h)));
        if (crop.isEmpty()) return null;
        int sample = 1;
        while ((long) crop.width() * crop.height() / sample / sample > pixels
                || Math.max(crop.width(), crop.height()) / sample > 8192) sample *= 2;
        if (Math.max(w, h) / sample <= Math.max(base.getWidth(), base.getHeight())) return null;
        var options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap tile = decoder.decodeRegion(crop, options);
        if (tile == null) return null;
        return new ZoomRegion(g, base, tile, new RectF((float) crop.left / w, (float) crop.top / h,
                (float) crop.right / w, (float) crop.bottom / h));
    }
}
