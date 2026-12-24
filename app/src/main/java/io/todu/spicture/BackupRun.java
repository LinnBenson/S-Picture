package io.todu.spicture;

import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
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
        var pending = batch;
        if (connection != null && pending != null) {
            // 立即停止读写，给上传线程留出删除临时文件的时间。网络阻塞时只断开本轮连接。
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (batch == pending && server == connection) connection.abortBackground();
            }, 1000);
        } else if (connection != null) {
            connection.abortBackground();
        }
        ReadCancellation.closeAsync(() -> {
            var current = batch;
            if (current != null) current.abort();
            query.cancel();
        });
    }
}
