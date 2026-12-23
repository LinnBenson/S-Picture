package io.todu.spicture;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/** 让解码器按偏移读取网络视频，协议连接只在独立的文件回调线程上使用。 */
final class MpgInput extends ProxyFileDescriptorCallback {
    private final HandlerThread thread = new HandlerThread("MpgInput");
    private final RemoteSource source;
    private final BooleanSupplier stopped;
    private Handler handler;
    private final Runnable bufferChanged;
    private final Runnable fill = this::prefetch;
    private final long length;
    private final int seconds;
    private volatile int limit, available;
    private byte[] ring;
    private long cursor = -1, end;
    private boolean queued;
    private volatile boolean background, seeking, finished;
    private final Runnable resumeReads = () -> {
        seeking = false;
        schedule();
    };

    // 先让出文件回调线程。若 VLC 在内部缓冲中完成定位，没有新读取也会恢复预取。
    void seeking() {
        seeking = true;
        handler.removeCallbacks(resumeReads);
        handler.postDelayed(resumeReads, 500);
    }

    // 环形缓冲只能在文件回调线程释放。快速重播时忽略尚未执行的清理。
    void finished(boolean value) {
        finished = value;
        if (!value) return;
        handler.post(() -> {
            if (!finished || stopped.getAsBoolean()) return;
            handler.removeCallbacks(fill);
            handler.removeCallbacks(resumeReads);
            queued = seeking = false;
            ring = null;
            cursor = end = -1;
            available = 0;
        });
    }

    void background(boolean hidden) {
        background = hidden;
        handler.post(() -> {
            if (stopped.getAsBoolean()) return;
            if (!background) schedule();
            else if (cursor == end) ring = null;
        });
    }

    private MpgInput(Server server, Media item, VideoRanges ranges, BooleanSupplier cancelled, int seconds,
            Runnable bufferChanged) {
        this.bufferChanged = bufferChanged;
        this.seconds = seconds;
        length = item.size;
        stopped = cancelled;
        source = server.source(item.remote, length, cancelled).reuse(ranges);
    }

    static ParcelFileDescriptor open(Gallery g, Server server, Media item, VideoRanges ranges,
            BooleanSupplier cancelled, Runnable bufferChanged, java.util.function.Consumer<MpgInput> opened) throws IOException {
        if (item.uri != null) {
            var file = g.getContentResolver().openFileDescriptor(item.uri, "r");
            if (file == null) throw new IOException("无法打开本机视频");
            return file;
        }
        if (server == null) throw new IOException("网络相册已关闭");
        int seconds = g.prefs.getInt(Media3Video.BUFFER_KEY, Media3Video.DEFAULT_BUFFER_SECONDS);
        if (seconds < Media3Video.MIN_BUFFER || seconds > Media3Video.MAX_BUFFER)
            seconds = Math.max(10, g.prefs.getInt(Playback.SKIP_KEY, Playback.DEFAULT_SKIP)) + 10;
        var input = new MpgInput(server, item, ranges, cancelled, seconds, bufferChanged);
        input.thread.start();
        try {
            input.handler = new Handler(input.thread.getLooper());
            var descriptor = g.getSystemService(StorageManager.class).openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY, input, input.handler);
            opened.accept(input);
            return descriptor;
        } catch (IOException | RuntimeException error) {
            input.onRelease();
            throw error;
        }
    }

    @Override
    public long onGetSize() {
        return source.getSize();
    }

    @Override
    public int onRead(long offset, int size, byte[] data) throws ErrnoException {
        try {
            if (offset >= length || size <= 0) return 0;
            if (seeking) {
                handler.removeCallbacks(resumeReads);
                seeking = false;
            }
            // 实际读取和预取在同一回调线程执行；定位超出窗口时立即放弃旧预取。
            if (offset < cursor || offset > end) end = offset;
            cursor = offset;
            int copied = 0;
            while (cursor < end && copied < size) {
                int at = (int) (cursor % ring.length);
                int n = (int) Math.min(end - cursor, Math.min(size - copied, ring.length - at));
                System.arraycopy(ring, at, data, copied, n);
                cursor += n;
                copied += n;
            }
            if (copied < size && cursor < length) {
                int n = source.readAt(cursor, data, copied, size - copied);
                cursor += n;
                copied += n;
                end = cursor;
            }
            publishBuffer();
            schedule();
            return copied;
        } catch (IOException error) {
            throw new ErrnoException("read", OsConstants.EIO, error);
        }
    }

    // 按平均码率把时间换成字节，VBR 视频的缓冲时长为近似值。
    int bufferedMillis(int duration) {
        if (duration <= 0 || length <= 0) return 0;
        if (limit == 0) {
            Runtime vm = Runtime.getRuntime();
            long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
            long budget = Math.min(12L << 20, Math.min(vm.maxMemory() / 32, Math.max(128L << 10, free / 8)));
            limit = (int) Math.min(Math.min(length, budget),
                    Math.ceil((double) length * seconds * 1000 / duration));
            handler.post(this::schedule);
        }
        int bytes = available;
        return bytes < 0 ? duration : (int) Math.min(duration, (double) duration * bytes / length);
    }

    // 预读到文件末尾时，播放器内部仍有已取走但尚未播放的数据，不能只按环形缓冲估算。
    private void publishBuffer() {
        int previous = available;
        available = end == length ? -1 : (int) (end - cursor);
        if ((previous < 0) != (available < 0)) bufferChanged.run();
    }

    private void schedule() {
        if (finished || background || seeking || queued || limit <= 0 || cursor < 0 || end >= length || stopped.getAsBoolean()) return;
        if (end - cursor >= limit) return;
        queued = handler.post(fill);
    }

    // 每次只补一个块，优先处理已经到达的播放和跳转请求。
    private void prefetch() {
        queued = false;
        if (finished || background || seeking || stopped.getAsBoolean() || end >= length || end - cursor >= limit) return;
        if (ring == null) ring = new byte[limit];
        int at = (int) (end % ring.length);
        int size = (int) Math.min(limit - (end - cursor),
                Math.min(VideoRanges.BLOCK, ring.length - at));
        try {
            int n = source.readSome(end, ring, at, size);
            if (n <= 0) return;
            end += n;
            publishBuffer();
            schedule();
        } catch (IOException ignored) {
            // 预读失败等待下一次真实读取，避免空转重试。
        }
    }

    @Override
    public void onRelease() {
        handler.removeCallbacksAndMessages(null);
        ring = null;
        try {
            source.close();
        } catch (IOException ignored) {
        } finally {
            thread.quitSafely();
        }
    }
}
