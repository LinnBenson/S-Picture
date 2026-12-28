package io.todu.spicture;

import java.io.InterruptedIOException;
import java.util.function.BooleanSupplier;

/** 手动上限由同时运行的文件任务共享。一次取得整份预算，避免多个文件各占一部分后互相等待。 */
final class SmbSlots {
    static final SmbSlots uploads = new SmbSlots();
    static final SmbSlots downloads = new SmbSlots();
    private int used;

    synchronized Lease acquire(int setting, int wanted, BooleanSupplier stopped) throws InterruptedIOException {
        if (setting == 0) return new Lease(0);
        int count = Math.max(1, Math.min(setting, wanted));
        while (used + count > setting) {
            if (stopped.getAsBoolean()) throw new InterruptedIOException();
            try {
                wait(150);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
        if (stopped.getAsBoolean()) throw new InterruptedIOException();
        used += count;
        return new Lease(count);
    }

    final class Lease implements AutoCloseable {
        private int count;

        private Lease(int count) { this.count = count; }

        @Override public void close() {
            synchronized (SmbSlots.this) {
                if (count == 0) return;
                used -= count;
                count = 0;
                SmbSlots.this.notifyAll();
            }
        }
    }
}
