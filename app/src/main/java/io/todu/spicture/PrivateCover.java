package io.todu.spicture;

import android.graphics.Bitmap;
import android.net.Uri;
import android.widget.ImageView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.MultiTransformation;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation;
import com.bumptech.glide.load.resource.bitmap.FitCenter;

import java.security.MessageDigest;

/** 在 Glide 解码线程先模糊再交给视图，避免滚动或封面切换时闪出原图。 */
final class PrivateCover extends BitmapTransformation {
    private static final PrivateCover INSTANCE = new PrivateCover();
    private static final int SIDE = 24;
    private static final int RADIUS = 12;
    private static final double[] WEIGHTS = weights();

    static void load(Gallery g, ImageView image, Media item, Uri cover) {
        image.setTag(null);
        var file = item == null ? null : MediaLoad.previewFile(g, item);
        var request = Glide.with(g).asBitmap().load(file == null ? CacheCipher.cover(cover) : file)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .disallowHardwareConfig()
                .override(SIDE, SIDE)
                .transform(new MultiTransformation<Bitmap>(java.util.List.of(new FitCenter(), INSTANCE)));
        if (item == null) request.skipMemoryCache(true);
        else request.signature(new com.bumptech.glide.signature.ObjectKey(item.contentKey()));
        if (file == null && item != null && "image/tiff".equals(item.mime))
            request.set(PhotoFormats.MIME, item.mime);
        if (file == null && item != null && item.video())
            request.frame(0).set(VideoThumbnail.VIDEO, item).set(VideoThumbnail.CANCELLED, g.net.previews.session());
        request.into(image);
    }

    // 标准差为封面长边的六分之一。小图分两次卷积，计算量不随屏幕分辨率增长。
    private static double[] weights() {
        var result = new double[RADIUS * 2 + 1];
        double sum = 0;
        for (int i = -RADIUS; i <= RADIUS; i++)
            sum += result[i + RADIUS] = Math.exp(-i * i / 32.0);
        for (int i = 0; i < result.length; i++) result[i] /= sum;
        return result;
    }

    @Override
    protected Bitmap transform(BitmapPool pool, Bitmap source, int width, int height) {
        int w = source.getWidth(), h = source.getHeight();
        int[] pixels = new int[w * h];
        int[] temp = new int[pixels.length];
        source.getPixels(pixels, 0, w, 0, 0, w, h);
        blur(pixels, temp, w, 1);
        blur(temp, pixels, h, w);
        Bitmap result = pool.get(w, h, Bitmap.Config.ARGB_8888);
        // 两遍卷积都用 Color.rgb 写满整张图，复用池中的位图也应按不透明封面绘制。
        result.setHasAlpha(false);
        result.setPixels(pixels, 0, w, 0, 0, w, h);
        return result;
    }

    private static void blur(int[] source, int[] target, int length, int stride) {
        for (int index = 0; index < target.length; index++) {
            int pos = index / stride % length;
            double red = 0, green = 0, blue = 0;
            for (int i = -RADIUS; i <= RADIUS; i++) {
                int offset = Math.max(0, Math.min(length - 1, pos + i)) - pos;
                int color = source[index + offset * stride];
                double weight = WEIGHTS[i + RADIUS];
                red += ((color >> 16) & 255) * weight;
                green += ((color >> 8) & 255) * weight;
                blue += (color & 255) * weight;
            }
            target[index] = android.graphics.Color.rgb((int) red, (int) green, (int) blue);
        }
    }

    @Override
    public void updateDiskCacheKey(MessageDigest digest) {
        digest.update("spicture.private.cover.v2".getBytes(CHARSET));
    }
}
