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

    void run(List<Media> items, int first, int count, int offset, int total,
            ServerUpload writer, TransferBatch.Copy copy) throws Exception {
        var batch = new TransferBatch(count, limits, stopped, false,
                (sum, slot, percent) -> report(offset + first, total, sum, slot, count, items, first));
        cancelled.batch = batch;
        try {
            batch.run(items, first, (index, read, bytes) -> {
                if (writer != null) {
                    boolean smb = writer.smbTarget();
                    if (smb) bytes.localSmb(count, limits.smbUpload());
                    bytes.network(smb, false, read::abort);
                }
                copy.run(index, read, bytes);
            });
        } finally {
            cancelled.batch = null;
        }
    }

    private void report(int base, int total, int sum, int slot, int count, List<Media> items, int first) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastReport < 500 || cancelled.getAsBoolean()) return;
        lastReport = now;
        long size = 0;
        for (int i = 0; i < count; i++) size += items.get(first + i).size;
        double bytes = transferred + size * (sum / (100d * count));
        double rate = bytes * 1000d / Math.max(1, now - started) / 1048576;
        Backup.progress = new Backup.Progress((int) ((100L * base + sum) / total),
                String.format(Locale.CHINA, "%d / %d  ·  %.1f MB/s", base + slot + 1, total, rate));
    }
}
