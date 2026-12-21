package io.todu.spicture;


import java.io.*;
import androidx.exifinterface.media.ExifInterface;
import java.util.*;
import java.util.concurrent.*;

/** 目录、当前原图和邻图各用一条串行队列。原图使用独立文件句柄，不与目录争用协议通道。 */
final class RemoteDownloads {
    private final Gallery gallery;
    private final Map<Media, Transfer> pending = new IdentityHashMap<>();
    private final ThreadPoolExecutor worker = queue();
    private final ThreadPoolExecutor foreground = queue();
    private final ThreadPoolExecutor prefetch = queue();

    private static ThreadPoolExecutor queue() {
        var executor = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    RemoteDownloads(Gallery gallery) {
        this.gallery = gallery;
    }

    static File directory(Gallery gallery) {
        return new File(gallery.getCacheDir(), "network-files");
    }

    void execute(Runnable task) {
        worker.execute(task);
    }

    private record Listener(Runnable done, Runnable failed, java.util.function.IntConsumer progress) {}

    // 当前页和邻图可能同时需要同一个文件，最后一个订阅者离开时才停止传输。
    Runnable fetch(Server server, Media media, Runnable done, Runnable failed, boolean ahead,
            java.util.function.IntConsumer progress) {
        var transfer = pending.computeIfAbsent(media, item -> new Transfer(server, item));
        var listener = new Listener(done, failed, progress);
        transfer.listeners.add(listener);
        if (progress != null) {
            transfer.reporting = true;
            progress.accept(transfer.percent);
        }
        if (transfer.listeners.size() == 1) (ahead ? prefetch : foreground).execute(transfer);
        // 已开始的预取沿用原传输，尚未开始的直接提升至前台队列。
        else if (!ahead && prefetch.remove(transfer)) foreground.execute(transfer);
        return () -> {
            if (!transfer.listeners.remove(listener)) return;
            if (progress != null)
                transfer.reporting = transfer.listeners.stream().anyMatch(l -> l.progress() != null);
            if (!transfer.listeners.isEmpty()) return;
            pending.remove(media, transfer);
            transfer.cancelled = true;
            transfer.read.abort();
            foreground.remove(transfer);
            prefetch.remove(transfer);
        };
    }

    void discard(Set<Media> removed) {
        for (var item : removed) {
            var transfer = pending.remove(item);
            if (transfer == null) continue;
            transfer.cancelled = true;
            transfer.read.abort();
            transfer.listeners.clear();
            foreground.remove(transfer);
            prefetch.remove(transfer);
        }
    }

    void close() {
        for (var transfer : pending.values()) {
            transfer.cancelled = true;
            transfer.read.abort();
            transfer.listeners.clear();
        }
        pending.clear();
        worker.shutdownNow();
        foreground.shutdownNow();
        prefetch.shutdownNow();
    }

    private final class Transfer implements Runnable {
        final Server server;
        final Media media;
        final List<Listener> listeners = new ArrayList<>();
        volatile boolean cancelled, reporting;
        volatile int percent;

        // 下载和预取共用传输，只有分享面板订阅时才向主线程发送进度。
        private void report(int value, boolean checking) {
            percent = value;
            if (!reporting) return;
            gallery.runOnUiThread(() -> {
                if (cancelled || gallery.isDestroyed() || pending.get(media) != this) return;
                for (var listener : listeners)
                    if (listener.progress() != null) listener.progress().accept(percent);
            });
        }
        final long ticket = CacheCleanup.revision();
        final ReadCancellation read = new ReadCancellation(this::stopped);

        boolean stopped() {
            return cancelled || media.removed || !CacheCleanup.current(ticket);
        };

        Transfer(Server server, Media media) {
            this.server = server;
            this.media = media;
        }

        @Override
        public void run() {
            if (cancelled) return;
            File file = null;
            try {
                var dir = directory(gallery);
                dir.mkdirs();
                String extension =
                        android.webkit.MimeTypeMap.getSingleton()
                                .getExtensionFromMimeType(media.mime);
                file =
                        CacheParts.create("remote-" + media.thumbnailId() + ".",
                                extension == null ? ".bin" : "." + extension, dir);
                try (var source = server.source(media.remote, media.size, read).observe(media);
                        var output = new FileOutputStream(file)) {
                    InputStream in = source.input();
                    if (media.size > 524288 && media.mime.equals("image/jpeg")
                            && MediaLoad.previewFile(gallery, media) == null)
                        in = preview(in);
                    var bytes = new TransferBytes(media.size,
                            server.dav != null && !WebDav.strong(media.remoteTag), this::stopped);
                    bytes.report(this::report).copy(in, output);
                    if (media.transferredDigest == null) bytes.remember(media);
                }
                if (media.video() && !cancelled) {
                    try (var reader = new android.media.MediaMetadataRetriever()) {
                        reader.setDataSource(file.getAbsolutePath());
                        media.duration =
                                Long.parseLong(
                                        reader.extractMetadata(
                                                android.media.MediaMetadataRetriever
                                                        .METADATA_KEY_DURATION));
                    } catch (Exception ignored) {
                        // 时长缺失时仍允许播放器打开。
                    }
                }
                // 文件关闭后再移除 .part。交给界面前一直持有，避免清理线程提前回收。
                String name = file.getName();
                File complete = new File(dir, name.substring(0, name.length() - ".part".length()));
                DownloadCache.hold(complete);
                if (stopped() || !CacheCleanup.publish(ticket, file, complete)) {
                    DownloadCache.release(gallery, complete);
                    throw new IOException();
                }
                gallery.runOnUiThread(() -> {
                    try {
                        finish(complete);
                    } finally {
                        DownloadCache.release(gallery, complete);
                    }
                });
            } catch (Exception error) {
                if (!cancelled) gallery.runOnUiThread(() -> finish(null));
            } finally {
                CacheParts.finish(file);
            }
        }

        // 从正在下载的第一段读取内嵌预览。把原字节接回流首，不二次请求文件头。
        private InputStream preview(InputStream in) throws IOException {
            byte[] header = new byte[65536];
            new DataInputStream(in).readFully(header);
            try {
                var bitmap = RemotePreview.embedded(new ExifInterface(new ByteArrayInputStream(header)), 512);
                if (bitmap != null) gallery.runOnUiThread(() -> {
                    if (!cancelled && gallery.viewer != null && gallery.viewer.m == media)
                        gallery.viewer.showEmbedded(bitmap);
                });
            } catch (IOException | RuntimeException ignored) {
                // 缺少预览或 EXIF 损坏时继续传输原图。
            }
            return new SequenceInputStream(new ByteArrayInputStream(header), in);
        }

        private void finish(File file) {
            // 下载完成至主线程交付之间，用户仍可能离页或重新绑定同一张照片。
            if (!pending.remove(media, this) || cancelled || gallery.isDestroyed()) {
                if (file != null) file.delete();
                return;
            }
            if (file != null && stopped()) {
                file.delete();
                file = null;
            }
            if (file != null) DownloadCache.attach(media, file);
            for (Listener listener : new ArrayList<>(listeners)) {
                if (listeners.remove(listener))
                    (file == null ? listener.failed() : listener.done()).run();
            }
        }
    }
}
