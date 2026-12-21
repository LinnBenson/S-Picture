package io.todu.spicture;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;

import com.bumptech.glide.Glide;
import com.bumptech.glide.Priority;
import com.bumptech.glide.load.engine.DiskCacheStrategy;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 流解码失败时给 Glide 提供可定位的只读描述符，复用已读取的区段，不落盘原图。 */
final class OriginalPreview {
    private static final Semaphore SLOT = new Semaphore(1, true);

    // 分层图和 RAW 不经过普通流解码，避免为检测格式而顺序读完整个网络文件。
    static Bitmap special(Gallery g, RemoteSource source, int edge, BooleanSupplier stopped, String mime) {
        var budget = new PreviewBudget(() -> true);
        if ("image/jxl".equals(mime) && source.getSize() > budget.remaining()) return null;
        return load(g, source.limit(budget), null, edge, stopped, mime);
    }

    static Bitmap load(Gallery g, RemoteSource source, java.io.File local,
            int edge, BooleanSupplier stopped, String mime) {
        if (stopped.getAsBoolean()) return null;
        boolean acquired = false;
        HandlerThread reader = null;
        try {
            while (!acquired) {
                if (stopped.getAsBoolean()) return null;
                acquired = SLOT.tryAcquire(80, TimeUnit.MILLISECONDS);
            }
            if (stopped.getAsBoolean()) return null;
            if (local != null && local.isFile()) return decode(g, local, edge, stopped, mime);
            reader = new HandlerThread("PreviewSeek", android.os.Process.THREAD_PRIORITY_BACKGROUND);
            reader.start();
            var storage = g.getSystemService(StorageManager.class);
            try (var descriptor = storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,
                    new RemoteFile(source, stopped), new Handler(reader.getLooper()))) {
                if (MediaFormats.specialImage(mime)) {
                    byte[] header = new byte[12];
                    if (source.readAt(0, header, 0, header.length) != header.length) return null;
                    var options = new com.bumptech.glide.load.Options().set(PhotoFormats.MIME, mime);
                    var kind = PhotoFormats.identify(header, options);
                    if (kind == null || stopped.getAsBoolean()) return null;
                    var result = PhotoFormats.read(descriptor, kind, edge);
                    return result == null || stopped.getAsBoolean() ? null : RemotePreview.fit(result, edge);
                }
                return decode(g, descriptor, edge, stopped, mime);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception unavailable) {
            return null;
        } finally {
            if (reader != null) reader.quitSafely();
            if (acquired) SLOT.release();
        }
    }

    private static Bitmap decode(Gallery g, Object model, int edge, BooleanSupplier stopped, String mime)
            throws InterruptedException, java.util.concurrent.ExecutionException {
        var requests = Glide.with(g.getApplicationContext());
        var task = requests.asBitmap().load(model).set(PhotoFormats.MIME, mime)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .skipMemoryCache(true)
                .priority(Priority.LOW)
                .disallowHardwareConfig()
                .centerInside()
                .submit(edge, edge);
        try {
            Bitmap decoded = task.get();
            // Glide 请求结束后，网格和写盘线程还需要使用这张小图。
            return stopped.getAsBoolean() ? null : decoded.copy(Bitmap.Config.ARGB_8888, false);
        } finally {
            requests.clear(task);
        }
    }

    private static final class RemoteFile extends ProxyFileDescriptorCallback {
        private final RemoteSource source;
        private final BooleanSupplier stopped;

        RemoteFile(RemoteSource source, BooleanSupplier stopped) {
            this.source = source;
            this.stopped = stopped;
        }

        @Override public long onGetSize() { return source.getSize(); }

        @Override public int onRead(long offset, int size, byte[] data) throws ErrnoException {
            if (stopped.getAsBoolean()) throw new ErrnoException("read", OsConstants.ECANCELED);
            try {
                return Math.max(0, source.readAt(offset, data, 0, size));
            } catch (IOException unavailable) {
                throw new ErrnoException("read", OsConstants.EIO);
            }
        }

        @Override public void onRelease() {
            // 外层预览任务统一关闭网络连接。
        }
    }
}
