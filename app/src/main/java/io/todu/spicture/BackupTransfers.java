package io.todu.spicture;

import android.os.SystemClock;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 普通相册和加密相册共用单次任务的并发预算、取消信号及进度节流。 */
final class BackupTransfers {
    final NetworkConcurrency.Transfer limits;
    private final BackupRun cancelled;
    final BooleanSupplier stopped;
    private final long started = SystemClock.elapsedRealtime();
    private long lastReport;
    long transferred;

    BackupTransfers(NetworkConcurrency.Transfer limits, BackupRun cancelled, BooleanSupplier stopped) {
        this.limits = limits;
        this.cancelled = cancelled;
        this.stopped = stopped;
    }

    void run(Server server, List<Media> items, int first, int width, int count, int offset, int total,
            ServerUpload writer, TransferBatch.Copy copy) throws Exception {
        var batch = new TransferBatch(width, limits, stopped, false,
                (sum, slot, percent, values) -> report(offset + first, total, sum, slot, values, items, first)).queued(count).observe(server, writer != null, false);
        cancelled.batch = batch;
        try {
            batch.run(items, first, (index, read, bytes) -> {
                if (writer != null) {
                    boolean smb = writer.smbTarget();
                    if (smb) bytes.smbUpload(width, limits.smbUpload());
                    bytes.network(smb, false, read::abort);
                }
                copy.run(index, read, bytes);
            });
        } finally {
            cancelled.batch = null;
        }
    }

    private void report(int base, int total, int sum, int slot, int[] values, List<Media> items, int first) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastReport < 500 || cancelled.getAsBoolean()) return;
        lastReport = now;
        // 各文件按自己的大小折算，避免小图先完成时高估大视频的进度。
        double bytes = transferred;
        for (int i = 0; i < values.length; i++)
            bytes += items.get(first + i).size * (values[i] / 100d);
        double rate = bytes * 1000d / Math.max(1, now - started) / 1048576;
        Backup.progress = new Backup.Progress((int) ((100L * base + sum) / total),
                String.format(Locale.ROOT, "%d / %d  ·  %.1f MB/s", base + slot + 1, total, rate));
    }
}
