package io.todu.spicture;

import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;

import com.github.penfeizhou.animation.apng.APNGDrawable;
import com.github.penfeizhou.animation.loader.StreamLoader;
import org.aomedia.avif.android.AvifDecoder;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** 静态图加载完成后才为当前页探测动画。缩略图、邻页以及普通静态图不保留解码器。 */
final class PhotoAnimation {
    private final Gallery g;
    private final ImageView view;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable advance = this::decode;
    private volatile boolean closed;
    private boolean paused, busy, ended, probing = true;
    private Runnable pendingEdit;
    private APNGDrawable png;
    private AvifDecoder avif;
    // 原生 AVIF 解码器持有压缩数据的地址，在 release 前保持映射有效。
    private ByteBuffer data;
    private double[] durations;
    private int index, loops, width, height;
    private Bitmap front, back;

    private PhotoAnimation(Gallery g, ImageView view) {
        this.g = g;
        this.view = view;
    }

    static PhotoAnimation open(Viewer viewer, Media item, ImageView view) {
        if (item.uri == null || view.getDrawable() instanceof android.graphics.drawable.Animatable) return null;
        boolean png = "image/png".equals(item.mime) || "image/apng".equals(item.mime);
        if (!png && !"image/avif".equals(item.mime)) return null;
        var animation = new PhotoAnimation(viewer.g, view);
        Uri uri = item.uri;
        animation.g.io.execute(() -> animation.prepare(uri, png));
        return animation;
    }

    private void prepare(Uri uri, boolean isPng) {
        try {
            var resolver = g.getContentResolver();
            if (closed) return;
            if (isPng) {
                try (var raw = resolver.openInputStream(uri)) {
                    if (raw == null || !animatedPng(new DataInputStream(raw))) return;
                }
                var drawable = new APNGDrawable(new StreamLoader() {
                    @Override protected InputStream getInputStream() throws IOException {
                        var input = resolver.openInputStream(uri);
                        if (input == null) throw new IOException();
                        return input;
                    }
                });
                drawable.setAutoPlay(false);
                if (drawable.getIntrinsicWidth() <= 0 || drawable.getIntrinsicHeight() <= 0) return;
                main.post(() -> {
                    if (closed) {
                        drawable.stop();
                        return;
                    }
                    png = drawable;
                    resumeIfVisible();
                });
            } else {
                try (var file = resolver.openFileDescriptor(uri, "r")) {
                    if (file == null || file.getStatSize() < 16 || file.getStatSize() > 128L << 20) return;
                    try (var stream = new android.os.ParcelFileDescriptor.AutoCloseInputStream(file.dup())) {
                        var channel = stream.getChannel();
                        ByteBuffer header = ByteBuffer.allocate(256);
                        if (channel.read(header, 0) < 16 || header.getInt(4) != 0x66747970) return;
                        int end = Math.min(header.position(), header.getInt(0));
                        for (int n = 8; n + 4 <= end; n += 4) {
                            if (n == 12 || header.getInt(n) != 0x61766973) continue;
                            var mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, file.getStatSize());
                            var decoder = AvifDecoder.create(mapped, 2);
                            if (decoder != null) main.post(() -> attach(decoder, mapped));
                            break;
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException | LinkageError ignored) {
            // 动画不可用时保留已经显示的静态预览。
        } finally {
            main.post(() -> {
                probing = false;
                if (!closed && pendingEdit != null && g.foreground()) pendingEdit.run();
                pendingEdit = null;
            });
        }
    }

    // acTL 必须出现在首个 IDAT 前。按块读取，避免把压缩数据误判成动画标记。
    static boolean animatedPng(DataInputStream input) throws IOException {
        if (input.readLong() != 0x89504e470d0a1a0aL) return false;
        int remaining = 2 << 20;
        while (remaining >= 12) {
            int length = input.readInt(), type = input.readInt();
            if (length < 0 || length > remaining - 12 || type == 0x49444154 || type == 0x49454e44) break;
            if (type == 0x6163544c) return length == 8 && input.readInt() > 0;
            if (type == 0x49484452) {
                if (length != 13) return false;
                int w = input.readInt(), h = input.readInt();
                if (w <= 0 || h <= 0 || (long) w * h > 12000000) return false;
                length -= 8;
            }
            int skip = length + 4;
            while (skip > 0) {
                int n = input.skipBytes(skip);
                if (n == 0) {
                    if (input.read() < 0) return false;
                    n = 1;
                }
                skip -= n;
            }
            remaining -= length + 12;
        }
        return false;
    }

    private void attach(AvifDecoder decoder, ByteBuffer buffer) {
        if (closed || decoder.getFrameCount() < 2 || decoder.getFrameCount() > 10000) {
            decoder.release();
            return;
        }
        data = buffer;
        avif = decoder;
        durations = decoder.getFrameDurations();
        double scale = Math.min(1d, 2048d / Math.max(decoder.getWidth(), decoder.getHeight()));
        width = Math.max(1, (int) Math.round(decoder.getWidth() * scale));
        height = Math.max(1, (int) Math.round(decoder.getHeight() * scale));
        resumeIfVisible();
    }

    // 快速点击编辑时等当前探测结束，不再另开一个文件读取相同的头部。
    boolean waitForProbe(Runnable edit) {
        if (!probing) return false;
        pendingEdit = edit;
        return true;
    }

    boolean animated() { return png != null || avif != null; }

    private void resumeIfVisible() {
        if (!paused && g.foreground() && g.viewer != null && g.viewer.image == view
                && g.viewer.editor == null) resume();
    }

    void resume() {
        paused = false;
        if (closed || ended) return;
        if (png != null) {
            if (view.getDrawable() != png) view.setImageDrawable(png);
            if (png.isPaused()) png.resume();
            else if (!png.isRunning()) png.start();
        } else if (avif != null && !busy && !main.hasCallbacks(advance)) decode();
    }

    void pause() {
        paused = true;
        main.removeCallbacks(advance);
        if (png != null && png.isRunning()) png.pause();
    }

    private void decode() {
        if (busy || paused || closed || ended) return;
        busy = true;
        long start = android.os.SystemClock.uptimeMillis();
        g.io.execute(() -> {
            boolean ok = false;
            try {
                if (back == null) back = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                if (!closed) ok = avif.nthFrame(index, back) == 0;
            } catch (RuntimeException | LinkageError ignored) {
                // 遇到损坏的后续帧就停在最后一张有效画面。
            }
            boolean success = ok;
            main.post(() -> present(success, start));
        });
    }

    private void present(boolean success, long start) {
        busy = false;
        if (closed) {
            release();
            return;
        }
        if (!success) ended = true;
        if (ended || paused) return;
        Bitmap old = front;
        front = back;
        back = old;
        view.setImageBitmap(front);
        long delay = durations != null && index < durations.length ? Math.round(durations[index] * 1000) : 100;
        if (++index == avif.getFrameCount()) {
            index = 0;
            int repeats = avif.getRepetitionCount();
            if (repeats >= 0 && ++loops > repeats) ended = true;
        }
        if (!ended) main.postAtTime(advance, start + Math.max(16, delay));
    }

    void close() {
        closed = true;
        pendingEdit = null;
        main.removeCallbacks(advance);
        if (png != null) png.stop();
        if (!busy) release();
    }

    private void release() {
        if (avif != null) avif.release();
        avif = null;
        data = null;
        front = back = null;
    }
}
