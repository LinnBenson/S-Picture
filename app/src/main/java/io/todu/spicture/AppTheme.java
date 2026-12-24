package io.todu.spicture;

import android.content.SharedPreferences;
import android.content.res.Configuration;

/** 系统切换日夜模式时 Android 会重建活动，创建窗口前重新读取颜色。 */
final class AppTheme {
    private static final String KEY = "appTheme";
    static boolean dark;

    static int selected(SharedPreferences prefs) {
        int mode = prefs.getInt(KEY, 0);
        return mode == 1 || mode == 2 ? mode : 0;
    }

    static void apply(SharedPreferences prefs, Configuration config) {
        int mode = selected(prefs);
        dark = mode == 2 || mode == 0
                && (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        Screen.applyColors();
    }

    static boolean select(Gallery g, int mode) {
        boolean previous = dark;
        g.prefs.edit().putInt(KEY, mode).apply();
        apply(g.prefs, g.getResources().getConfiguration());
        // 复用设置页的刷新流程，避免重建活动打断悬浮播放或重新扫描媒体库。
        if (previous == dark) return false;
        g.setTheme(dark ? R.style.GalleryDark : R.style.GalleryTheme);
        g.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Screen.BG));
        return true;
    }

    static int color(int light, int night) {
        return dark ? night : light;
    }
}
