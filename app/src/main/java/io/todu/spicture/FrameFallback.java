package io.todu.spicture;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import androidx.media3.common.MediaItem;
import androidx.media3.effect.Presentation;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.inspector.frame.FrameExtractor;

import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** 仅当系统提帧失败时启动 Media3，限制备用解码器数量，给前台播放器留出资源。 */
final class FrameFallback {
    // 高内存多核设备允许两个备用取帧任务并行，低内存设备仍只运行一个。
    private static final Semaphore decoder = new Semaphore(
            Runtime.getRuntime().availableProcessors() >= 6
                    && Runtime.getRuntime().maxMemory() >= (384L << 20) ? 2 : 1, true);

    static Bitmap read(Context context, Uri uri, ProgressiveMediaSource.Factory source,
            int edge, BooleanSupplier cancelled) {
        long deadline = android.os.SystemClock.elapsedRealtime() + 12000;
        boolean acquired = false;
        try {
            while (!cancelled.getAsBoolean() && android.os.SystemClock.elapsedRealtime() < deadline) {
                if (decoder.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                    acquired = true;
                    break;
                }
            }
            if (!acquired || cancelled.getAsBoolean()) return null;
            // 等待其他视频释放解码器的时间不挤占当前视频实际提帧的时间。
            deadline = android.os.SystemClock.elapsedRealtime() + 12000;
            var builder = new FrameExtractor.Builder(context.getApplicationContext(), MediaItem.fromUri(uri))
                    .setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    .setEffects(List.of(Presentation.createForHeight(source == null ? Math.min(360, edge) : edge)));
            if (source != null) builder.setMediaSourceFactory(source);
            if (cancelled.getAsBoolean()) return null;
            try (var extractor = builder.build()) {
                if (cancelled.getAsBoolean()) return null;
                var request = extractor.getThumbnail();
                while (!cancelled.getAsBoolean() && android.os.SystemClock.elapsedRealtime() < deadline) {
                    try {
                        return request.get(100, TimeUnit.MILLISECONDS).bitmap;
                    } catch (TimeoutException pending) {
                        // 等待期间响应滑出网格和打开详情，不阻塞主线程。
                    }
                }
                request.cancel(true);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | RuntimeException unavailable) {
            // 不支持的编码交给网格显示文件名。
        } finally {
            if (acquired) decoder.release();
        }
        return null;
    }
}
