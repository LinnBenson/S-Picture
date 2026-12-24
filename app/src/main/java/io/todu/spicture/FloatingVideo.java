package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.Intent;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.provider.Settings;
import android.view.*;

/** 悬浮窗独立持有播放画面，前台页面可继续导航。 */
final class FloatingVideo {
    static final int REQUEST = 71;
    private final Viewer viewer;
    FloatingPanel window;
    private WindowManager.LayoutParams params;
    private FloatingBounds bounds;
    private boolean requesting, playing;
    private int time;
    private float aspect;

    FloatingVideo(Viewer viewer) {
        this.viewer = viewer;
    }

    boolean active() {
        return window != null;
    }

    void request() {
        Gallery g = viewer.g;
        if (active() || requesting || viewer.playback == null) return;
        time = viewer.player.getCurrentPosition();
        playing = viewer.playback.playing();
        aspect = viewer.player.displayAspect();
        if (!(aspect > 0)) {
            int w = viewer.m.width, h = viewer.m.height;
            if (w <= 0 || h <= 0) {
                w = viewer.video.getWidth();
                h = viewer.video.getHeight();
            }
            aspect = w > 0 && h > 0 ? (float) w / h : 16f / 9;
        }
        if (Settings.canDrawOverlays(g)) {
            open();
            return;
        }
        requesting = true;
        try {
            g.startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + g.getPackageName())), REQUEST);
        } catch (RuntimeException e) {
            requesting = false;
            g.toast(tr(R.string.ui_allow_display_over_other_apps_in));
        }
    }

    // 网络视频的真实尺寸可能晚于首帧准备回调。
    void updateAspect(float value) {
        if ((!active() && !requesting) || !Float.isFinite(value) || value <= 0
                || Math.abs(value - aspect) < .001f) return;
        aspect = value;
        if (active()) {
            bounds.videoAspect(value);
            resize();
        }
    }

    void resume() {
        if (requesting) {
            requesting = false;
            if (Settings.canDrawOverlays(viewer.g)) open();
            else {
                viewer.g.toast(tr(R.string.ui_overlay_permission_not_granted));
                viewer.switchWindow(time, playing);
            }
        }
    }

    private void open() {
        Gallery g = viewer.g;
        bounds = new FloatingBounds(g.dp(224), g.dp(152), aspect);
        window = new FloatingPanel(g, bounds, this::layoutWindow, this::saveBounds, viewer::stop);
        params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        // 悬浮窗是独立窗口，按当前相册单独设置截屏保护。
        if (g.security.locked(g.album)) params.flags |= WindowManager.LayoutParams.FLAG_SECURE;
        params.gravity = Gravity.TOP | Gravity.LEFT;
        resize();
        try {
            g.getWindowManager().addView(window, params);
        } catch (RuntimeException e) {
            remove();
            g.toast(tr(R.string.ui_cannot_open_floating_window));
            if (playing && viewer.playback != null && !viewer.playback.playing())
                viewer.playback.toggle();
            return;
        }
        if (!g.prefs.contains("floatWidth")) saveBounds();
        viewer.switchWindow(time, playing);
        if (active()) viewer.detachForPlayback();
    }

    // 使用可用屏幕边界，避免折叠或旋转后关闭按钮留在屏幕外。
    void resize() {
        if (!active()) return;
        Gallery g = viewer.g;
        var manager = g.getWindowManager();
        var metrics = manager.getCurrentWindowMetrics();
        var bars = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int width = metrics.getBounds().width() - bars.left - bars.right;
        int height = metrics.getBounds().height() - bars.top - bars.bottom;
        bounds.screen(width, height, g.dp(320), g.dp(400));
        bounds.restore(g.dp(g.prefs.getFloat("floatWidth", 0)), g.dp(g.prefs.getFloat("floatHeight", 0)),
                g.prefs.getFloat("floatX", 1), g.prefs.getFloat("floatY", 0));
        layoutWindow();
    }

    // 尺寸按 dp 存储，位置按可移动范围归一化，折叠后的临时限幅不覆盖偏好。
    private void saveBounds() {
        if (!active()) return;
        float density = viewer.g.getResources().getDisplayMetrics().density;
        viewer.g.prefs.edit().putFloat("floatWidth", bounds.width / density)
                .putFloat("floatHeight", bounds.height / density)
                .putFloat("floatX", bounds.horizontal()).putFloat("floatY", bounds.vertical()).apply();
    }

    // 拖动时复用窗口边界，不再逐帧查询系统栏和屏幕尺寸。
    private void layoutWindow() {
        if (!active() || params.x == bounds.x && params.y == bounds.y
                && params.width == bounds.width && params.height == bounds.height) return;
        params.x = bounds.x;
        params.y = bounds.y;
        params.width = bounds.width;
        params.height = bounds.height;
        if (window.isAttachedToWindow()) viewer.g.getWindowManager().updateViewLayout(window, params);
    }

    void remove() {
        requesting = false;
        if (!active()) return;
        if (viewer.g.floatingViewer == viewer) {
            viewer.g.floatingViewer = null;
            viewer.g.updateReadPriority();
            viewer.g.updates.resume();
            Server server = viewer.videoServer;
            if (server != null && server != viewer.g.net.server) new Thread(server::close).start();
        }
        if (window.getParent() != null) viewer.g.getWindowManager().removeViewImmediate(window);
        window = null;
        bounds = null;
    }
}
