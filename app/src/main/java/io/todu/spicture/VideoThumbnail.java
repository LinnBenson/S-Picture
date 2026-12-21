package io.todu.spicture;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.Option;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;

import java.io.IOException;

/** 本机和网络视频共用同一套选帧规则，内嵌封面优先于自动截帧。 */
final class VideoThumbnail implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {
    static final Option<Media> VIDEO = Option.memory("io.todu.spicture.video");
    static final Option<java.util.function.BooleanSupplier> CANCELLED =
            Option.memory("io.todu.spicture.cancelled", () -> false);
    private final Context context;
    private final Glide glide;

    VideoThumbnail(Glide glide, Context context) {
        this.context = context.getApplicationContext();
        this.glide = glide;
    }

    @Override
    public boolean handles(ParcelFileDescriptor file, Options options) {
        return options.get(VIDEO) != null;
    }

    @Override
    public BitmapResource decode(ParcelFileDescriptor file, int w, int h, Options options)
            throws IOException {
        var cancelled = options.get(CANCELLED);
        if (cancelled.getAsBoolean()) return null;
        Media item = options.get(VIDEO);
        if (item == null || item.uri == null) return null;
        int edge = Math.max(w, h);
        if (edge <= 0) edge = 512;
        Bitmap frame = null;
        try (var reader = new MediaMetadataRetriever()) {
            reader.setDataSource(file.getFileDescriptor());
            frame = read(reader, item, edge, cancelled);
        } catch (IOException | RuntimeException unavailable) {
            // 系统无法解析时使用原始内容地址，避免复制本机视频。
        }
        if (frame == null && !cancelled.getAsBoolean()) {
            Thread worker = Thread.currentThread();
            frame = FrameFallback.read(context, item.uri, null, edge, () -> cancelled.getAsBoolean() || worker.isInterrupted());
        }
        return BitmapResource.obtain(frame, glide.getBitmapPool());
    }

    static Bitmap read(MediaMetadataRetriever reader, Media media, int edge,
            java.util.function.BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) return null;
        long duration = 0;
        try {
            duration = Long.parseLong(reader.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION));
            if (media != null && duration > 0) media.duration = duration;
        } catch (RuntimeException ignored) {
            // 没有时长的文件仍可尝试按时间取帧。
        }
        if (cancelled.getAsBoolean()) return null;
        Bitmap cover = embedded(reader, edge, media == null || media.remote != null);
        if (cover != null || cancelled.getAsBoolean()) return cover;
        Bitmap first = frame(reader, 0, edge);
        if (cancelled.getAsBoolean()) return first;
        if (first == null) return frame(reader, -1, edge);
        if (!blank(first) || cancelled.getAsBoolean()) return first;

        // 临时帧单独持有，避免最终缩略图交给 Glide 后，复用池回收正在显示的位图。
        var reference = media == null ? null : media.firstFrame;
        var show = reference == null ? null : reference.get();
        if (show != null) {
            int w = first.getWidth(), h = first.getHeight();
            float ratio = Math.min(1f, 192f / Math.max(w, h));
            Bitmap preview = Bitmap.createScaledBitmap(first, Math.max(1, Math.round(w * ratio)),
                    Math.max(1, Math.round(h * ratio)), true);
            show.accept(preview == first ? first.copy(Bitmap.Config.ARGB_8888, false) : preview);
        }
        // 只补取一次。短片取中点，避免定位到片尾；失败时保留原帧。
        long timeUs = duration > 0 && duration <= 30000 ? duration * 500 : 30000000L;
        if (cancelled.getAsBoolean()) return first;
        // 网络视频优先取靠近开头的关键帧，减少远距离跳读。
        if (media == null || media.remote != null) timeUs = Math.min(timeUs, 3000000L);
        Bitmap later = frame(reader, timeUs, edge);
        if (later == null) return first;
        if (later != first) first.recycle();
        return later;
    }

    private static Bitmap frame(MediaMetadataRetriever reader, long timeUs, int edge) {
        try {
            // 直接定位邻近关键帧，长 GOP 视频无需从前一个关键帧逐帧解码到目标时间。
            return reader.getScaledFrameAtTime(timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static Bitmap embedded(MediaMetadataRetriever reader, int edge, boolean network) {
        try {
            byte[] data = reader.getEmbeddedPicture();
            if (data == null) return null;
            var options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, options);
            int size = Math.max(options.outWidth, options.outHeight);
            if (size <= 0 || (network && size < edge)) return null;
            options.inSampleSize = Math.max(1, Integer.highestOneBit(size / edge));
            options.inJustDecodeBounds = false;
            return BitmapFactory.decodeByteArray(data, 0, data.length, options);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    // 均匀采样 16 × 16 个点，黑白分开计数，避免将高反差画面当成空白。
    private static boolean blank(Bitmap frame) {
        int black = 0, white = 0;
        for (int y = 1; y < 32; y += 2) {
            for (int x = 1; x < 32; x += 2) {
                int pixel = frame.getPixel(x * frame.getWidth() / 32, y * frame.getHeight() / 32);
                int r = (pixel >> 16) & 255, g = (pixel >> 8) & 255, b = pixel & 255;
                if (r <= 24 && g <= 24 && b <= 24) black++;
                else if (r >= 231 && g >= 231 && b >= 231) white++;
            }
        }
        return Math.max(black, white) * 100 >= 85 * 256;
    }
}
