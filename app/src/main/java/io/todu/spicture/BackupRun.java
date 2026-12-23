package io.todu.spicture;

import android.os.CancellationSignal;
import java.util.function.BooleanSupplier;

/** 每轮独占取消信号，异步关闭旧连接时不会碰到刚恢复的任务。 */
final class BackupRun implements BooleanSupplier {
    final CancellationSignal query = new CancellationSignal();
    volatile Server server;
    volatile TransferBatch batch;
    private final BooleanSupplier stale;
    private volatile boolean cancelled;

    BackupRun(BooleanSupplier stale) {
        this.stale = stale;
    }

    @Override public boolean getAsBoolean() {
        return cancelled || stale.getAsBoolean();
    }

    void cancel() {
        cancelled = true;
        var connection = server;
        if (connection != null) connection.abortBackup();
        ReadCancellation.closeAsync(() -> {
            var current = batch;
            if (current != null) current.abort();
            query.cancel();
        });
    }
}
