package io.todu.spicture;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.system.Os;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.model.UnitModelLoader;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;

import org.aomedia.avif.android.AvifDecoder;

import java.io.IOException;
import java.nio.channels.FileChannel;

/** 系统流解码失败后，使用文件描述符读取静态 AVIF，复用 Glide 的尺寸变换和缓存。 */
final class AvifPreview implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {
    private static boolean installed;
    private final BitmapPool pool;

    static synchronized void install(android.content.Context context) {
        if (installed) return;
        Glide glide = Glide.get(context);
        CacheCipher.install(glide, context);
        // 远程预览可直接提交只读描述符，沿用本地图片的解码器。
        glide.getRegistry().append(ParcelFileDescriptor.class, ParcelFileDescriptor.class,
                new UnitModelLoader.Factory<ParcelFileDescriptor>());
        glide.getRegistry()
                .prepend(
                        ParcelFileDescriptor.class,
                        Bitmap.class,
                        new AvifPreview(glide.getBitmapPool()));
        glide.getRegistry().append(ParcelFileDescriptor.class, Bitmap.class, new ExtraImages(glide));
        glide.getRegistry().prepend(ParcelFileDescriptor.class, Bitmap.class, new VideoThumbnail(glide, context));
        installed = true;
    }

    private AvifPreview(BitmapPool pool) {
        this.pool = pool;
    }

    @Override
    public boolean handles(ParcelFileDescriptor source, Options options) {
        // 不移动文件指针，其他格式继续由原解码器读取。
        // 部分编码器将 avif 写入兼容品牌，主品牌使用通用的 mif1。
        byte[] header = new byte[64];
        try {
            int count = Os.pread(source.getFileDescriptor(), header, 0, header.length, 0);
            if (count < 12) return false;
            if (PhotoFormats.identify(header, options) != null) return true;
            var box = java.nio.ByteBuffer.wrap(header);
            int end = Math.min(count, box.getInt());
            if (box.getInt() != 0x66747970) return false; // ftyp
            for (int offset = 8; offset + 4 <= end; offset += 4) {
                if (offset == 12) continue; // 次版本号不属于品牌列表。
                int brand = box.getInt(offset);
                if (brand == 0x61766966 || brand == 0x61766973) return true; // avif、avis
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public synchronized BitmapResource decode(
            ParcelFileDescriptor source, int width, int height, Options options)
            throws IOException {
        long length = source.getStatSize();
        if (length <= 0 || length > Integer.MAX_VALUE) return null;
        // 映射压缩数据，限制同时解码的原图数量，避免多张高像素照片抢占内存。
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(source.dup())) {
            byte[] header = new byte[12];
            if (input.getChannel().read(java.nio.ByteBuffer.wrap(header), 0) != header.length) return null;
            var kind = PhotoFormats.identify(header, options);
            if (kind != null)
                return BitmapResource.obtain(PhotoFormats.read(source, kind, Math.max(width, height)), pool);
            var data = input.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, length);
            var info = new AvifDecoder.Info();
            if (!AvifDecoder.getInfo(data, (int) length, info)
                    || info.width <= 0
                    || info.height <= 0) return null;
            double scale = Math.min(1d, 4096d / Math.max(info.width, info.height));
            if (width > 0 && height > 0)
                scale =
                        Math.min(
                                scale,
                                Math.max(
                                        (double) width / info.width,
                                        (double) height / info.height));
            int w = Math.max(1, (int) Math.round(info.width * scale));
            int h = Math.max(1, (int) Math.round(info.height * scale));
            Bitmap output = pool.getDirty(w, h, Bitmap.Config.ARGB_8888);
            if (AvifDecoder.decode(data, (int) length, output, 2))
                return BitmapResource.obtain(output, pool);
            pool.put(output);
            return null;
        } catch (LinkageError e) {
            throw new IOException("AVIF 解码器不可用", e);
        }
    }
}
