package io.todu.spicture;

import android.view.Gravity;
import android.widget.LinearLayout;

/** 根目录为第零层，范围只限制自动读取，不限制手动进入。 */
final class ScanRange {
    static final int ALL = 4;
    private static final String[] LABELS = {"当前目录", "1 层", "2 层", "3 层", "全部"};
    final LinearLayout row;
    int depth;

    static int saved(Gallery g, String key) {
        String pref = DirectoryScan.preference(key);
        // 原来的开关分别对应当前目录和全部，修改范围后直接保存层数。
        try {
            return g.prefs.getInt(pref, 0);
        } catch (ClassCastException oldSetting) {
            int depth = g.prefs.getBoolean(pref, false) ? ALL : 0;
            g.prefs.edit().putInt(pref, depth).apply();
            return depth;
        }
    }

    ScanRange(Gallery g, String key) {
        this(g, key, key == null ? 3 : saved(g, key));
    }

    // 配置表单传入原层数，用户点保存前不写入偏好。
    ScanRange(Gallery g, String key, int initial) {
        depth = initial;
        row = g.box(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        var label = g.label("扫描范围", 16, false);
        if (key != null) g.menuIcon(label, g.menuDrawable(R.drawable.ic_folder), false);
        g.flex(row, label);
        var value = g.label(LABELS[depth], 15, true);
        value.setTextColor(Screen.BLUE);
        if (key == null) {
            row.setMinimumHeight(g.dp(52));
            g.pad(value, 12, 0);
            g.feedback(row);
        } else {
            value.setPaddingRelative(g.dp(12), 0, 0, 0);
        }
        row.addView(value);
        g.taps.bind(row, v -> g.sortSheet("扫描范围", LABELS, i -> R.drawable.ic_folder, depth, next -> {
            depth = next;
            value.setText(LABELS[next]);
            if (key == null) return;
            g.prefs.edit().putInt(DirectoryScan.preference(key), next).apply();
            if (key.equals(g.album)) g.net.refreshScope(key);
        }, false));
    }
}
