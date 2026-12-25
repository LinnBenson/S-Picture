package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ProgressBar;

/** 快速命中缓存时不创建转圈控件，翻页时同时撤销延迟显示和超时回调。 */
final class DetailLoading {
    private static final long IDLE_MS = 30_000, MAX_WAIT_MS = 120_000;
    private long started;
    private final Viewer viewer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable show = this::display;
    private final Runnable timeout = this::expired;
    private ProgressBar spinner;
    private boolean pending;

    DetailLoading(Viewer viewer) {
        this.viewer = viewer;
    }

    void waitFor(int delay) {
        if (pending || spinner != null) return;
        pending = true;
        if (delay == 0) display();
        else main.postDelayed(show, delay);
    }

    private void display() {
        pending = false;
        Gallery g = viewer.g;
        if (!viewer.ownsPlayback() || g.isDestroyed()) return;
        spinner = new ProgressBar(g);
        spinner.setContentDescription(viewer.m.video() ? tr(R.string.ui_loading_video) : tr(R.string.ui_loading_original));
        position();
        if (viewer.m.video()) restartTimeout();
    }

    // 两种播放栏都在按钮内部显示加载状态，画面全屏时单独居中显示。
    void position() {
        if (spinner == null) return;
        Gallery g = viewer.g;
        Playback bar = viewer.videoBar;
        boolean inline = bar != null && (!viewer.dark || viewer.floating.active());
        FrameLayout host = inline ? bar.playSlot
                : viewer.floating.active() ? viewer.floating.window : viewer.canvas;
        // 小窗和详情复用同一个播放键，切换窗口时也要更新转圈颜色。
        int ink = inline && !viewer.floating.active() ? Screen.BLUE : Color.WHITE;
        spinner.setIndeterminateTintList(ColorStateList.valueOf(ink));
        spinner.setTranslationY(inline ? bar.loadingOffsetY() : 0f);
        if (spinner.getParent() == host) return;
        if (spinner.getParent() instanceof android.view.ViewGroup old) old.removeView(spinner);
        if (bar != null) bar.showLoading(inline);
        int size = g.dp(inline ? 20 : 52);
        spinner.setBackground(inline ? null : g.shape(0x99000000, 26));
        int inset = inline ? 0 : 12;
        g.pad(spinner, inset, inset);
        host.addView(spinner, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
    }

    // 新定位目标独立计时。仅在超时点读取进展，不用轮询播放器。
    void restartTimeout() {
        if (spinner == null) return;
        started = android.os.SystemClock.uptimeMillis();
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, IDLE_MS);
    }

    private void expired() {
        if (viewer.video == null || !viewer.ownsPlayback()) return;
        var ranges = viewer.videoRanges;
        long progress = ranges == null ? started : Math.max(started, ranges.lastRead);
        long deadline = Math.min(started + MAX_WAIT_MS, progress + IDLE_MS);
        if (android.os.SystemClock.uptimeMillis() < deadline) main.postAtTime(timeout, deadline);
        else viewer.movieError(viewer.video);
    }

    void clear() {
        main.removeCallbacks(show);
        main.removeCallbacks(timeout);
        pending = false;
        if (spinner != null && spinner.getParent() instanceof android.view.ViewGroup host)
            host.removeView(spinner);
        if (viewer.videoBar != null) viewer.videoBar.showLoading(false);
        spinner = null;
    }
}
