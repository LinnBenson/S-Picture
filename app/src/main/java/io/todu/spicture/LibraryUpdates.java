package io.todu.spicture;

import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

/** 只监听前台媒体事件，延迟用于合并同一批写入，不做周期轮询。 */
final class LibraryUpdates {
    static final String KEY = "libraryUpdates";
    static final String[] LABELS = {"关闭", "回到前台时", "变化后 1 秒", "变化后 5 秒"};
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
                    handler.removeCallbacks(dispatch);
                    handler.postDelayed(dispatch, mode() == 2 ? 1000 : 5000);
                }
            };

    LibraryUpdates(Gallery gallery) {
        this.gallery = gallery;
    }

    int mode() {
        return gallery.prefs.getInt(KEY, 2);
    }

    void setMode(int mode) {
        gallery.prefs.edit().putInt(KEY, mode).apply();
        reset();
        listen();
    }

    void start() {
        if (started) return;
        started = true;
        listen();
        if (seen && gallery.viewer != null) gallery.viewer.details.invalidate();
        if (seen && mode() != 0) dispatch();
        seen = true;
    }

    void stop() {
        started = false;
        reset();
    }

    void listen() {
        if (!started || registered || mode() < 2 || !gallery.allowed()) return;
        try {
            gallery.getContentResolver()
                    .registerContentObserver(Uri.parse("content://media/"), true, observer);
            registered = true;
        } catch (SecurityException denied) {
            gallery.toast("权限受限，无法跟踪媒体变化");
        }
    }

    void reset() {
        if (registered) gallery.getContentResolver().unregisterContentObserver(observer);
        registered = false;
        reading();
    }

    void reading() {
        handler.removeCallbacks(dispatch);
        dirty = false;
    }

    private void dispatch() {
        if (!started || mode() == 0 || !gallery.allowed()) return;
        dirty = true;
        resume();
    }

    void resume() {
        if (dirty && started && gallery.canAutoRefresh()) {
            dirty = false;
            gallery.reloadChanges();
        }
    }
}
