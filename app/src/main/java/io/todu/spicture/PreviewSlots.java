package io.todu.spicture;

import java.util.function.BooleanSupplier;

/** 列表和整册生成共用解码名额。只有工作线程等待，不阻塞主线程。 */
final class PreviewSlots {
    private int limit, active, manual, visibleWaiting, videos;
    private long revision;
    private boolean playing;
    private int transfers;

    synchronized void transfer(boolean start) {
        transfers += start ? 1 : -1;
        changed();
    }

    synchronized void resize(int count) {
        limit = count;
        changed();
    }

    synchronized void playing(boolean value) {
        playing = value;
        changed();
    }

    synchronized void changed() {
        revision++;
        notifyAll();
    }

    synchronized long revision() {
        return revision;
    }

    // 派发与等待之间可能恰好有任务完成，版本一致时才需要睡眠。
    synchronized void awaitChange(long observed, long millis) throws InterruptedException {
        if (revision == observed && millis > 0) wait(millis);
    }

    private boolean full(boolean video) {
        return active >= limit || (video && videos >= 3);
    }

    synchronized boolean enterList(boolean video, BooleanSupplier stopped) throws InterruptedException {
        visibleWaiting++;
        try {
            while (full(video) && !stopped.getAsBoolean()) wait();
            if (stopped.getAsBoolean()) return false;
            active++;
            if (video) videos++;
            return true;
        } finally {
            visibleWaiting--;
            changed();
        }
    }

    synchronized boolean tryBatch(boolean video, int networkLimit) {
        if (visibleWaiting > 0 || full(video) || manual >= (playing || transfers > 0 ? 1 : networkLimit)) return false;
        active++;
        manual++;
        if (video) videos++;
        return true;
    }

    synchronized void release(boolean batch, boolean video) {
        active--;
        if (batch) manual--;
        if (video) videos--;
        changed();
    }
}
