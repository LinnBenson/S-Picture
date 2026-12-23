package io.todu.spicture;

import static android.view.Gravity.*;

import android.graphics.Color;
import android.view.*;
import android.widget.*;

import androidx.appcompat.widget.SwitchCompat;

/** 设置项沿用原来的偏好键和确认流程，页面切换不写入选项。 */
final class SettingsOptions {
    private final Gallery g;
    private int cacheRequest;
    private long[] cacheSizes;
    private TextView pendingCacheDialog;

    SettingsOptions(Gallery gallery) {
        g = gallery;
    }

    void browsing(LinearLayout card) {
        var update = option(card, "自动刷新", LibraryUpdates.LABELS[g.updates.mode()], R.drawable.ic_replay);
        g.taps.bind((View) update.getParent(), v ->
                g.sortSheet("自动刷新", LibraryUpdates.LABELS, index -> index == 0 ? R.drawable.ic_close
                        : index == 1 ? R.drawable.ic_replay : R.drawable.ic_clock, g.updates.mode(), i -> {
                    g.updates.setMode(i);
                    update.setText(LibraryUpdates.LABELS[i]);
                }));
        toggle(card, "触感反馈", TapFeedback.HAPTIC, true, null, R.drawable.ic_haptic);
    }

    void privacy(LinearLayout block) {
        var card = card(block);
        var lock = option(card, "相册锁", g.security.enabled() ? "已开启" : "未开启");
        g.taps.bind((View) lock.getParent(), v -> g.security.settings());
        card = card(block);
        var permission = option(card, "照片和视频权限", accessLabel());
        permission.setTag(MediaAccess.class);
        g.taps.bind((View) permission.getParent(), v -> g.manageMedia());
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            var management = option(card, "媒体管理权限", "");
            management.setTag(MediaManagement.class);
            g.taps.bind((View) management.getParent(), v -> MediaManagement.open(g));
        }
        var files = option(card, "所有文件管理权限", FileAccess.status());
        files.setTag(FileAccess.class);
        g.taps.bind((View) files.getParent(), v -> FileAccess.open(g));
        var scan = option(card(block), "扫描本机文件夹", "选择目录");
        g.taps.bind((View) scan.getParent(), v -> AlbumScan.pick(g));
    }

    String accessLabel() {
        return switch (g.access()) {
            case FULL -> "全部";
            case IMAGES -> "仅照片";
            case VIDEOS -> "仅视频";
            case SELECTED -> "部分";
            case IMAGES_SELECTED -> "照片和部分视频";
            case VIDEOS_SELECTED -> "视频和部分照片";
            case NONE -> "未授权";
        };
    }

    void playback(LinearLayout block) {
        var card = card(block);
        toggle(card, "自动播放", Playback.AUTO_PLAY, Playback.DEFAULT_AUTO_PLAY);
        toggle(card, "自动循环", Playback.AUTO_LOOP, Playback.DEFAULT_AUTO_LOOP);
        toggle(card, "默认静音", Playback.OPEN_MUTED, Playback.DEFAULT_OPEN_MUTED);
        card = card(block);
        swipeOption(card);
        timeOption(card, "双击跳转", Playback.SKIP_KEY, Playback.DEFAULT_SKIP,
                "关闭", new int[] {0, 5, 10, 15, 30, 60}, 1, Integer.MAX_VALUE);
        timeOption(card(block), "网络视频预缓冲", Media3Video.BUFFER_KEY,
                Media3Video.DEFAULT_BUFFER_SECONDS, "自动", new int[] {0, 5, 10, 15, 30, 60, 120},
                Media3Video.MIN_BUFFER, Media3Video.MAX_BUFFER);
    }

    void network(LinearLayout block) {
        var card = card(block);
        String title = "图片预加载";
        String[] labels = new String[OriginalWindow.MAX_DISTANCE];
        for (int i = 0; i < labels.length; i++) labels[i] = "前后各 " + (i + 1) + " 张";
        var value = option(card, title, labels[OriginalWindow.distance(g) - 1]);
        g.taps.bind((View) value.getParent(), v ->
                g.sortSheet(title, labels, i -> R.drawable.ic_photos, OriginalWindow.distance(g) - 1, index -> {
                    g.prefs.edit().putInt(OriginalWindow.PREFERENCE, index + 1).apply();
                    value.setText(labels[index]);
                }));
        previewThreads(card);
        var video = card(block);
        var transfer = card(block);
        for (var setting : NetworkConcurrency.values()) {
            boolean playback = switch (setting) {
                case SMB_PLAY, SFTP_PLAY, DAV_PLAY -> true;
                default -> false;
            };
            concurrency(playback ? video : transfer, setting, playback ? R.drawable.ic_play : R.drawable.ic_copy);
        }
        var connections = option(card(block), "清除连接配置", connectionCount());
        g.taps.bind((View) connections.getParent(), v -> SavedConnection.clear(g,
                () -> connections.setText(connectionCount())));
    }

    private void concurrency(LinearLayout card, NetworkConcurrency setting, int icon) {
        String[] labels = setting.labels();
        var value = option(card, setting.title, labels[setting.index(g.prefs)]);
        g.taps.bind((View) value.getParent(), v ->
                g.sortSheet(setting.title, labels, i -> i == 0 ? R.drawable.ic_grid : icon,
                        setting.index(g.prefs), index -> {
                            setting.select(g.prefs, index);
                            value.setText(labels[index]);
                        }));
    }

    void storage(LinearLayout block) {
        var card = card(block);
        var labels = ThumbnailStore.limitLabels();
        String title = "缩略图缓存上限";
        var limit = option(card, title, labels[g.thumbnails.limitIndex()]);
        var cache = option(card(block), "清除缓存", cacheSizes == null ? "…" : cacheLabel());
        g.taps.bind((View) limit.getParent(), v ->
                g.sortSheet(title, labels, i -> R.drawable.ic_photos, g.thumbnails.limitIndex(), index -> {
                    int previous = g.thumbnails.limitIndex();
                    if (previous == index) return;
                    g.thumbnails.setLimit(g.prefs, index);
                    limit.setText(labels[index]);
                    if (index < previous) refreshCache(cache);
                }));
        refreshCache(cache);
        g.taps.bind((View) cache.getParent(), v -> {
            if (cacheSizes == null) pendingCacheDialog = cache;
            else CacheCleanup.confirm(g, cacheSizes, () -> refreshCache(cache));
        });
    }

    private void swipeOption(LinearLayout video) {
        String[] choices = {"左右翻页", "快进快退"};
        var value = option(video, "左右滑动",
                choices[g.prefs.getBoolean(Playback.SWIPE_SEEK, Playback.DEFAULT_SWIPE_SEEK) ? 1 : 0]);
        g.taps.bind((View) value.getParent(), v ->
                g.sortSheet("左右滑动", choices, index -> index == 0 ? R.drawable.ic_albums : R.drawable.ic_seek,
                        g.prefs.getBoolean(Playback.SWIPE_SEEK, Playback.DEFAULT_SWIPE_SEEK) ? 1 : 0, i -> {
                            g.prefs.edit().putBoolean(Playback.SWIPE_SEEK, i == 1).apply();
                            value.setText(choices[i]);
                        }));
    }

    private void previewThreads(LinearLayout storage) {
        var queue = g.net.previews;
        String[] labels = new String[PreviewQueue.MAX_THREADS + 1];
        labels[0] = "自动（最多 " + queue.automaticThreads() + "）";
        for (int i = 1; i < labels.length; i++) labels[i] = i + " 个线程";
        String title = "缩略图并发数";
        var value = option(storage, title, labels[queue.threadSetting()]);
        g.taps.bind((View) value.getParent(), v ->
                g.sortSheet(title, labels, i -> R.drawable.ic_grid, queue.threadSetting(), index -> {
                    queue.setThreads(index);
                    value.setText(labels[index]);
                }));
    }

    private String connectionCount() {
        // 已移除配置但保留密码的相册不计入可复用连接。
        return SavedConnection.list(g).size() + " 条";
    }

    String cacheLabel() {
        return cacheSizes == null ? "" : CacheCleanup.format(g, java.util.Arrays.stream(cacheSizes).sum());
    }

    private void refreshCache(TextView value) {
        int request = ++cacheRequest;
        cacheSizes = null;
        pendingCacheDialog = null;
        g.io.execute(() -> {
            g.thumbnails.enforceLimit();
            long[] sizes = CacheCleanup.measure(g);
            g.runOnUiThread(() -> {
                if (request != cacheRequest || g.isDestroyed()) return;
                cacheSizes = sizes;
                boolean show = pendingCacheDialog == value;
                pendingCacheDialog = null;
                if (show && value.isAttachedToWindow() && g.foreground())
                    CacheCleanup.confirm(g, sizes, () -> refreshCache(value));
                if (value.isAttachedToWindow()) value.setText(cacheLabel());
                TextView summary = g.root.findViewWithTag(CacheCleanup.class);
                if (summary != null) summary.setText(cacheLabel());
            });
        });
    }

    TextView option(LinearLayout card, String name, String value) {
        return option(card, name, value, 0);
    }

    TextView option(LinearLayout card, String name, String value, int icon) {
        return option(card, name, value, icon, true);
    }

    TextView option(LinearLayout card, String name, String value, int icon, boolean divider) {
        var row = line(card, icon, divider);
        var title = g.label(name, Screen.BODY, false);
        if (icon != 0) g.menuIcon(title, g.menuDrawable(icon), false);
        title.setPadding(g.dp(14), g.dp(8), 0, g.dp(8));
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        var current = g.label(value, 14, false);
        current.setTextColor(Screen.MUTED);
        current.setMaxWidth(g.dp(126));
        current.setMinHeight(g.dp(48));
        current.setGravity(END | CENTER_VERTICAL);
        row.addView(current);
        var arrow = g.getDrawable(R.drawable.ic_chevron).mutate();
        arrow.setTint(Screen.MUTED);
        arrow.setBounds(0, 0, g.dp(17), g.dp(17));
        current.setCompoundDrawablePadding(g.dp(5));
        current.setCompoundDrawablesRelative(null, null, arrow, null);
        current.setPadding(g.dp(8), g.dp(6), g.dp(12), g.dp(6));
        return current;
    }

    // 跳转和缓冲共用秒数选择器，零值分别代表关闭和自动。
    private void timeOption(LinearLayout card, String title, String key, int fallback,
            String zero, int[] values, int min, int max) {
        int initial = g.prefs.getInt(key, fallback);
        var current = option(card, title, initial == 0 ? zero : initial + " 秒");
        java.util.function.IntConsumer save = seconds -> {
            g.prefs.edit().putInt(key, seconds).apply();
            current.setText(seconds == 0 ? zero : seconds + " 秒");
        };
        g.taps.bind((View) current.getParent(), v -> {
            int seconds = g.prefs.getInt(key, fallback);
            String[] labels = new String[values.length + 1];
            int selected = values.length;
            for (int i = 0; i < values.length; i++) {
                labels[i] = values[i] == 0 ? zero : values[i] + " 秒";
                if (values[i] == seconds) selected = i;
            }
            labels[values.length] = selected == values.length ? "自定义 · " + seconds + " 秒" : "自定义";
            g.sortSheet(title, labels, i -> i == values.length ? R.drawable.ic_edit : R.drawable.ic_clock,
                    selected, index -> {
                if (index < values.length) save.accept(values[index]);
                else customSeconds(title, seconds == 0 ? (fallback == 0 ? 30 : fallback) : seconds,
                        min, max, save);
            }, true);
        });
    }

    private void customSeconds(String title, int seconds, int min, int max,
            java.util.function.IntConsumer save) {
        EditText input = new EditText(g);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine();
        input.setText(String.valueOf(seconds));
        input.setSelectAllOnFocus(true);
        g.prompt(title + "（秒）", input, "确定", () -> {
            try {
                int value = Integer.parseInt(input.getText().toString());
                if (value >= min && value <= max) {
                    save.accept(value);
                    return true;
                }
            } catch (NumberFormatException ignored) {
            }
            input.setError(max == Integer.MAX_VALUE ? "请输入正整数" : "请输入 " + min + " 至 " + max + " 秒");
            return false;
        }, null);
    }

    LinearLayout card(LinearLayout block) {
        var card = g.box(true);
        card.setBackground(g.shape(Color.WHITE, Screen.CARD_RADIUS));
        g.pad(card, 4, 1);
        var lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = g.dp(14);
        block.addView(card, lp);
        return card;
    }

    private LinearLayout line(LinearLayout card, int icon, boolean divider) {
        if (divider && card.getChildCount() > 0) g.divider(card, icon == 0 ? 14 : 50);
        var row = g.box(false);
        row.setMinimumHeight(g.dp(icon == 0 ? 52 : 56));
        g.feedback(row);
        card.addView(row, -1, -2);
        return row;
    }

    private void toggle(LinearLayout card, String title, String key, boolean defaultValue) {
        toggle(card, title, key, defaultValue, null, 0);
    }

    void toggle(LinearLayout card, String title, String key, boolean defaultValue,
            Runnable changed, int icon) {
        toggle(card, title, key, defaultValue, changed, icon, true);
    }

    void toggle(LinearLayout card, String title, String key, boolean defaultValue,
            Runnable changed, int icon, boolean divider) {
        var control = switchRow(card, title, icon, divider);
        control.setChecked(g.prefs.getBoolean(key, defaultValue));
        control.setOnCheckedChangeListener((v, enabled) -> {
            g.taps.change(key, enabled, v);
            if (changed != null) changed.run();
        });
    }

    SwitchCompat switchRow(LinearLayout card, String title, int icon, boolean divider) {
        var row = line(card, icon, divider);
        SwitchCompat control = g.toggleControl(title);
        if (icon != 0) g.menuIcon(control, g.menuDrawable(icon), false);
        control.setSoundEffectsEnabled(false);
        control.setHapticFeedbackEnabled(false);
        control.setClickable(true);
        row.addView(control, new LinearLayout.LayoutParams(0, -2, 1));
        // 整行可切换，读屏只保留原生开关一个焦点。
        row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.setSoundEffectsEnabled(false);
        row.setOnClickListener(v -> control.performClick());
        return control;
    }
}
