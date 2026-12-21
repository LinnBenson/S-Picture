package io.todu.spicture;

import android.os.SystemClock;
import android.util.Log;

/** 首帧前的累计耗时。只在启用调试日志时采样，不记录服务器、文件名或路径。 */
final class VideoStartup {
    private static final String TAG = "SPictureVideo";
    private final long start = SystemClock.elapsedRealtime();
    private volatile long firstData = -1;
    private volatile int reads, jumps, parallel;
    private volatile long bytes;
    private long next;
    private long prepare = -1, ready = -1, frame = -1;

    static VideoStartup begin(Media media) {
        return media.remote != null && Log.isLoggable(TAG, Log.DEBUG) ? new VideoStartup() : null;
    }

    void preparing() {
        prepare = elapsed();
    }

    void data() {
        if (firstData < 0) firstData = elapsed();
    }

    // 只统计实际交给播放器的未缓存区段，不记录媒体标识和偏移。
    void block(long position, int size, boolean reused) {
        if (reads > 0 && next != position) jumps++;
        next = position + size;
        reads++;
        bytes += size;
        if (reused) parallel++;
    }

    void ready() {
        ready = elapsed();
        if (frame >= 0) report();
    }

    void rendered() {
        frame = elapsed();
        if (ready >= 0) report();
    }

    private void report() {
        Log.d(TAG, "首播累计毫秒，开始准备=" + prepare + "，首次读取=" + firstData
                + "，就绪=" + ready + "，首帧=" + frame
                + "，读取 KiB=" + bytes / 1024 + "，块数=" + reads
                + "，并行命中=" + parallel + "，跳转=" + jumps);
    }

    private long elapsed() {
        return SystemClock.elapsedRealtime() - start;
    }
}
