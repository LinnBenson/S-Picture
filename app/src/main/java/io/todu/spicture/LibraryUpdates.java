package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

/** 只监听前台媒体事件，延迟用于合并同一批写入，不做周期轮询。 */
final class LibraryUpdates {
    private static final int DELAY_MS = 1000;
    private final Gallery gallery;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean started, seen, registered, dirty;
    private final Runnable dispatch = this::dispatch;
    private final ContentObserver observer =
            new ContentObserver(handler) {
                @Override
                public void onChange(boolean selfChange) {
                    if (!registered) return;
                    // 看图时列表刷新会延后，先让下一次打开信息时重读原件。
                    if (gallery.viewer != null) gallery.viewer.details.invalidate();
                    cancelPending();
                    handler.postDelayed(dispatch, DELAY_MS);
                }
            };

    LibraryUpdates(Gallery gallery) {
        this.gallery = gallery;
    }

    void start() {
        if (started) return;
        started = true;
        listen();
        if (seen && gallery.viewer != null) gallery.viewer.details.invalidate();
        if (seen) dispatch();
        seen = true;
    }

    void stop() {
        started = false;
        if (registered) gallery.getContentResolver().unregisterContentObserver(observer);
        registered = false;
        cancelPending();
    }

    void listen() {
        if (!started || registered || !gallery.allowed()) return;
        try {
            gallery.getContentResolver()
                    .registerContentObserver(Uri.parse("content://media/"), true, observer);
            registered = true;
        } catch (SecurityException denied) {
            gallery.toast(tr(R.string.ui_limited_access_cannot_track_media_changes));
        }
    }

    // 新通知重新计时，主动读取也会覆盖此前积累的变更。
    void cancelPending() {
        handler.removeCallbacks(dispatch);
        dirty = false;
    }

    private void dispatch() {
        if (!started || !gallery.allowed()) return;
        dirty = true;
        resume();
    }

    // 查询期间用户开始操作，等列表恢复空闲后再检查。
    void defer() {
        if (started && !handler.hasCallbacks(dispatch)) dirty = true;
    }

    void resume() {
        if (dirty && started && gallery.canAutoRefresh()) {
            dirty = false;
            gallery.reloadChanges();
        }
    }
}
