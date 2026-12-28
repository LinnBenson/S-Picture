package io.todu.spicture;


import java.io.*;
import androidx.exifinterface.media.ExifInterface;
import java.util.*;
import java.util.concurrent.*;

/** 当前原图和分享共用前台队列，邻图预取不占用目录队列。 */
final class RemoteDownloads {
    private final Gallery gallery;
    private final Map<Media, Transfer> pending = new IdentityHashMap<>();
    private final Object priority = new Object();
    private volatile Transfer focused;
    private final ThreadPoolExecutor worker = queue(1);
    private final ThreadPoolExecutor directories = queue(ScanPace.MAX);

    private final ThreadPoolExecutor foreground = queue(2);
    private final ThreadPoolExecutor prefetch = queue(2);

    private static ThreadPoolExecutor queue(int count) {
        var executor = new ThreadPoolExecutor(count, count, 15, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    RemoteDownloads(Gallery gallery) {
        this.gallery = gallery;
    }

    static File directory(Gallery gallery) {
        return new File(gallery.getCacheDir(), "network-files");
    }

    void readDirectory(Runnable task) {
        directories.execute(task);
    }

    void execute(Runnable task) {
        worker.execute(task);
    }

    private record Listener(Runnable done, Runnable failed, java.util.function.IntConsumer progress) {}

    // 当前页和邻图可能同时需要同一个文件，最后一个订阅者离开时才停止传输。
    Runnable fetch(Server server, Media media, Runnable done, Runnable failed, boolean ahead,
            java.util.function.IntConsumer progress, int width) {
        var transfer = pending.computeIfAbsent(media, item -> new Transfer(server, item));
        transfer.width = width;
        var listener = new Listener(done, failed, progress);
        transfer.listeners.add(listener);
        if (progress != null) {
            transfer.reporting = true;
            progress.accept(transfer.percent);
        }
        if (!ahead) {
            synchronized (priority) {
                transfer.primary = true;
                focused = transfer;
                priority.notifyAll();
            }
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
            transfer.abort();
            foreground.remove(transfer);
            prefetch.remove(transfer);
        };
    }

    void discard(Set<Media> removed) {
        for (var item : removed) {
            var transfer = pending.remove(item);
            if (transfer == null) continue;
            transfer.cancelled = true;
            transfer.abort();
            transfer.listeners.clear();
            foreground.remove(transfer);
            prefetch.remove(transfer);
        }
    }

    void close() {
        for (var transfer : pending.values()) {
            transfer.cancelled = true;
            transfer.abort();
            transfer.listeners.clear();
        }
        pending.clear();
        directories.shutdownNow();
        worker.shutdownNow();
        foreground.shutdownNow();
        prefetch.shutdownNow();
    }

    private static final class YieldPrefetch extends InterruptedIOException {}

    private final class Transfer implements Runnable {
        final Server server;
        final Media media;
        final List<Listener> listeners = new ArrayList<>();
        volatile boolean cancelled, reporting;
        volatile int percent, width;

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
        volatile boolean primary;
        private boolean holdingSlots;
        volatile TransferRead parallel;

        private void releasePriority() {
            synchronized (priority) {
                if (focused == this) focused = null;
                priority.notifyAll();
            }
        }

        // 翻页时让重叠窗口中的邻图暂让带宽。只在两次读取之间等待，不能持有协议锁。
        private void yieldToCurrent() throws InterruptedIOException {
            if (stopped()) throw new InterruptedIOException();
            // 手动档的预取持有总通道预算。必须先关闭流归还预算，不能占着通道等待当前页。
            if (primary || focused == null) return;
            if (holdingSlots) throw new YieldPrefetch();
            synchronized (priority) {
                while (!primary && focused != null && !stopped()) {
                    try {
                        priority.wait();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                }
                if (stopped()) throw new InterruptedIOException();
            }
        }

        void abort() {
            releasePriority();
            read.abort();
            var active = parallel;
            if (active != null) active.abort();
        }

        // 分享原件和大图共用下载设置，批量分享时为另一个文件预留通道。
        private InputStream open() throws Exception {
            var limits = new NetworkConcurrency.Transfer(gallery.prefs);
            if ((!media.video() || reporting || width > 1) && media.size >= TransferPipe.PARALLEL_MIN
                    || server.dav == null && !server.sftp() && limits.smbDownload() > 0) {
                parallel = new TransferRead(this::stopped, width, limits);
                if (stopped()) throw new InterruptedIOException();
                var stream = parallel.open(server, media, () -> primary);
                holdingSlots = server.dav == null && !server.sftp() && limits.smbDownload() > 0;
                return stream;
            }
            var source = server.source(media.remote, media.size, read).observe(media);
            return new FilterInputStream(source.input()) {
                @Override public void close() throws IOException {
                    source.close();
                }
            };
        }

        boolean stopped() {
            return cancelled || media.removed || !CacheCleanup.current(ticket);
        }

        Transfer(Server server, Media media) {
            this.server = server;
            this.media = media;
        }

        private boolean reuse() throws Exception {
            File cached = DownloadCache.recent(media);
            if (cached == null) return false;
            try {
                if (stopped()) throw new InterruptedIOException();
                server.checkVersion(media, read);
            } catch (Exception changed) {
                DownloadCache.release(gallery, cached);
                throw changed;
            }
            gallery.runOnUiThread(() -> {
                try {
                    if (!stopped() && !gallery.isDestroyed() && pending.get(media) == this)
                        finish(cached);
                    else if (!cancelled && !gallery.isDestroyed()) finish(null);
                } finally {
                    DownloadCache.release(gallery, cached);
                }
            });
            return true;
        }

        @Override
        public void run() {
            if (cancelled) return;
            File file = null;
            boolean retry = false;
            try {
                yieldToCurrent();
                if (reuse()) return;
                yieldToCurrent();
                var dir = directory(gallery);
                dir.mkdirs();
                String extension =
                        android.webkit.MimeTypeMap.getSingleton()
                                .getExtensionFromMimeType(media.mime);
                file =
                        CacheParts.create("remote-" + media.thumbnailId() + ".",
                                extension == null ? ".bin" : "." + extension, dir);
                try (var input = open(); var output = new FileOutputStream(file)) {
                    InputStream in = primary ? input : new FilterInputStream(input) {
                        @Override public int read(byte[] b, int offset, int length) throws IOException {
                            yieldToCurrent();
                            return super.read(b, offset, length);
                        }
                    };
                    if (primary && !reporting && width == 1 && media.size > 524288 && media.mime.equals("image/jpeg"))
                        in = preview(in);
                    boolean digest = server.dav != null && !WebDav.strong(media.remoteTag);
                    var bytes = new TransferBytes(media.size, digest, this::stopped);
                    // 只给正在查看的大图重叠读网和落盘。弱版本仍须逐块计算原件摘要。
                    if (primary && !reporting && width == 1 && !digest && parallel != null
                            && !media.video() && media.size >= (8L << 20) && PhotoBudget.parallelism() > 1)
                        bytes.network(server.dav == null && !server.sftp(), false, parallel::abort);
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
                if (stopped() || !DownloadCache.publish(ticket, file, complete)) {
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
            } catch (YieldPrefetch yielded) {
                retry = true;
            } catch (Exception error) {
                if (!cancelled) gallery.runOnUiThread(() -> finish(null));
            } finally {
                CacheParts.finish(file);
                holdingSlots = false;
                // 旧任务完全释放资源后才重排，保留翻页期间获得的前台优先级。
                if (!retry) releasePriority();
                else gallery.runOnUiThread(() -> {
                    if (pending.get(media) == this && !cancelled)
                        (primary ? foreground : prefetch).execute(this);
                });
            }
        }

        // 所有探测字节都接回流首，不重复请求，不修改缓存原件。
        private InputStream preview(InputStream in) throws IOException {
            byte[] header = new byte[65536];
            var input = new DataInputStream(in);
            input.readFully(header);
            int used = header.length;
            int scan = JpegScan.start(header);
            if (primary && scan >= 0 && PhotoBudget.parallelism() > 1) {
                int end = JpegScan.end(header, scan, used);
                // 按网络短读增量识别首轮扫描。大图适当放宽上限，找到边界立即交给解码器。
                int limit = media.size >= (8L << 20) ? 1024 << 10 : 384 << 10;
                while (end < 0 && used < limit && !stopped()) {
                    if (used == header.length) header = Arrays.copyOf(header, Math.min(limit, used * 2));
                    int n = input.read(header, used, header.length - used);
                    if (n <= 0) break;
                    end = JpegScan.end(header, used - 1, used + n);
                    used += n;
                }
                if (end > scan) {
                    byte[] frame = Arrays.copyOf(header, end + 2);
                    frame[end + 1] = (byte) 0xd9;
                    decodePreview(frame, true);
                }
            } else if (MediaLoad.previewFile(gallery, media) == null) {
                decodePreview(header, false);
            }
            return new SequenceInputStream(new ByteArrayInputStream(header, 0, used), in);
        }

        private void decodePreview(byte[] data, boolean progressive) {
            if (stopped() || gallery.io.isShutdown()) return;
            gallery.io.execute(() -> {
                if (stopped() || !primary) return;
                try {
                    var bitmap = progressive ? firstScan(data)
                            : RemotePreview.embedded(new ExifInterface(new ByteArrayInputStream(data)), 512);
                    if (bitmap != null) gallery.runOnUiThread(() -> {
                        if (!stopped() && pending.get(media) == this && gallery.viewer != null
                                && gallery.viewer.m == media) gallery.viewer.showEmbedded(bitmap);
                    });
                } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                    // 临时预览不完整时继续等待原图。
                }
            });
        }

        private android.graphics.Bitmap firstScan(byte[] data) throws IOException {
            var source = android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(data));
            return android.graphics.ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                float scale = 960f / Math.max(w, h);
                if (scale < 1) decoder.setTargetSize(Math.max(1, Math.round(w * scale)),
                        Math.max(1, Math.round(h * scale)));
            });
        }

        private void finish(File file) {
            releasePriority();
            // 下载完成至主线程交付之间，用户仍可能离页或重新绑定同一张照片。
            if (!pending.remove(media, this) || cancelled || gallery.isDestroyed()) {
                if (file != null) DownloadCache.discard(gallery, file);
                return;
            }
            if (file != null && stopped()) {
                DownloadCache.discard(gallery, file);
                file = null;
            }
            if (file != null) DownloadCache.attach(gallery, media, file);
            for (Listener listener : new ArrayList<>(listeners)) {
                if (listeners.remove(listener))
                    (file == null ? listener.failed() : listener.done()).run();
            }
        }
    }
}
