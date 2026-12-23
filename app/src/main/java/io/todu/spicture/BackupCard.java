package io.todu.spicture;

import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

/** 备份提示只更新卡片和消息箱，不替换设置页或打断前台操作。 */
final class BackupCard extends LinearLayout implements SharedPreferences.OnSharedPreferenceChangeListener {
    private final Gallery g;
    private final TextView destination, detail;
    private final LinearLayout controls, summary;
    private LinearLayout actions;
    private boolean canBackup, canSync;
    private final ImageView statusIcon;
    private final View dot;
    private final ProgressBar progress;
    private final Runnable tick = this::updateProgress;

    BackupCard(Gallery gallery, SettingsOptions options) {
        super(gallery);
        g = gallery;
        setOrientation(VERTICAL);
        setBackground(g.shape(0xffdeedfb, Screen.CARD_RADIUS));
        var header = g.box(false);
        g.pad(header, 16, 16);
        var art = new ImageView(g);
        g.icon(art, R.drawable.backup_photos);
        art.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(art, g.dp(60), g.dp(54));
        var labels = g.box(true);
        g.pad(labels, 14, 0);
        labels.addView(g.label("相册备份", 18, true), -1, -2);
        destination = g.label("", 14, false);
        destination.setTextColor(Screen.BLUE);
        destination.setPadding(0, g.dp(4), 0, 0);
        destination.setMaxLines(2);
        destination.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(destination, -1, -2);
        header.addView(labels, new LayoutParams(0, -2, 1));
        var arrow = new ImageView(g);
        g.icon(arrow, R.drawable.ic_chevron);
        g.tint(arrow, Screen.BLUE);
        header.addView(arrow, g.dp(18), g.dp(18));
        g.feedback(header);
        g.taps.bind(header, view -> menu(options));
        addView(header, -1, -2);
        controls = g.box(true);
        controls.setPadding(0, 0, 0, g.dp(12));
        addView(controls, -1, -2);
        var row = g.box(false);
        row.setBackground(g.shape(0xaaffffff, 12));
        summary = g.box(false);
        summary.setMinimumHeight(g.dp(48));
        g.feedback(summary);
        g.taps.bind(summary, v -> showAlbums());
        row.addView(summary, new LayoutParams(0, -2, 1));
        statusIcon = new ImageView(g);
        var iconBounds = new LayoutParams(g.dp(22), g.dp(22));
        iconBounds.setMarginStart(g.dp(10));
        summary.addView(statusIcon, iconBounds);
        detail = g.label("", Screen.CAPTION, false);
        detail.setPadding(g.dp(7), g.dp(8), 0, g.dp(8));
        summary.addView(detail, new LayoutParams(0, -2, 1));
        var inbox = new FrameLayout(g);
        var button = g.button(R.drawable.ic_backup_inbox, "备份消息", this::messages);
        g.tint(button, Screen.MUTED);
        inbox.addView(button, -1, -1);
        dot = new View(g);
        dot.setBackground(g.shape(0xffe45b40, 4));
        var badge = new FrameLayout.LayoutParams(g.dp(8), g.dp(8), Gravity.TOP | Gravity.END);
        badge.setMargins(0, g.dp(10), g.dp(10), 0);
        inbox.addView(dot, badge);
        row.addView(inbox, g.dp(48), g.dp(48));
        var strip = new LayoutParams(-1, -2);
        strip.setMargins(g.dp(12), 0, g.dp(12), 0);
        controls.addView(row, strip);
        progress = new ProgressBar(g, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(Screen.BLUE));
        var bar = new LayoutParams(-1, g.dp(6));
        bar.setMargins(g.dp(12), 0, g.dp(12), 0);
        controls.addView(progress, bar);
    }

    // 弹窗打开期间，任务状态变化也要同步到两个按钮。
    private void updateActions() {
        if (actions == null) return;
        for (int i = 0; i < actions.getChildCount(); i++) {
            boolean enabled = i == 0 ? canBackup : canSync;
            View button = actions.getChildAt(i);
            button.setEnabled(enabled);
            button.setAlpha(enabled ? 1f : .45f);
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        g.prefs.registerOnSharedPreferenceChangeListener(this);
        refresh();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        g.prefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onDetachedFromWindow();
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if (key != null && (key.startsWith(Backup.STATUS) || Backup.TARGET.equals(key)
                || Backup.MODE.equals(key) || Backup.PAUSE.equals(key) || Backup.ALBUMS.equals(key)
                || Backup.UNREAD_ERROR.equals(key))) refresh();
    }

    private void refresh() {
        String key = g.prefs.getString(Backup.TARGET, null);
        var albums = Backup.albums(g.prefs);
        int done = 0;
        boolean busy = false, error = false;
        for (String path : albums) {
            int state = g.prefs.getInt(Backup.STATUS + path, Backup.WAIT);
            if (state == Backup.DONE) done++;
            if (state == Backup.BUSY) busy = true;
            if (state == Backup.ERROR) error = true;
        }
        removeCallbacks(tick);
        boolean paused = g.prefs.getBoolean(Backup.PAUSE, false);
        int mode = g.prefs.getInt(Backup.MODE, Backup.AUTO);
        String title = key == null ? "选择网络相册" : g.title(key);
        if (!title.contentEquals(destination.getText())) destination.setText(title);
        boolean ready = key != null && !busy && mode != Backup.RESTORE
                && (mode == Backup.AUTO || error || albums.isEmpty());
        summary.setEnabled(!albums.isEmpty());
        canSync = ready;
        canBackup = ready && !albums.isEmpty();
        updateActions();
        String status = paused ? "已暂停" : albums.isEmpty()
                ? mode == Backup.MERGE ? "等待同步"
                : Backup.discover(g.prefs) ? "自动发现新相册" : "长按相册开启备份"
                : mode == Backup.RESTORE ? busy ? "正在恢复" : "等待恢复"
                : busy ? mode == Backup.MERGE ? "正在同步" : "正在备份"
                : error ? "备份未完成" : mode == Backup.MERGE ? "等待同步"
                : done == albums.size() ? "备份完成" : "等待备份";
        controls.setVisibility(key == null ? GONE : VISIBLE);
        boolean complete = !paused && !busy && !error && !albums.isEmpty()
                && mode == Backup.AUTO && done == albums.size();
        g.icon(statusIcon, busy ? R.drawable.ic_backup_busy : error ? R.drawable.ic_backup_error
                : complete ? R.drawable.ic_backup_done : R.drawable.ic_backup_wait);
        g.tint(statusIcon, error && !busy ? Screen.DANGER : complete ? 0xff23765e : Screen.BLUE);
        detail.setTextColor(error && !busy ? Screen.DANGER : Screen.MUTED);
        detail.setText(albums.isEmpty() ? status : status + "  ·  " + albums.size() + " 个相册");
        progress.setVisibility(busy ? VISIBLE : GONE);
        if (busy) updateProgress();
        dot.setVisibility(g.prefs.contains(Backup.UNREAD_ERROR) ? VISIBLE : GONE);
    }

    private void updateProgress() {
        var state = Backup.progress;
        progress.setProgress(state == null ? 0 : state.percent());
        if (state != null) {
            String action = switch (g.prefs.getInt(Backup.MODE, Backup.AUTO)) {
                case Backup.RESTORE -> "正在恢复";
                case Backup.MERGE -> "正在同步";
                default -> "正在备份";
            };
            String text = action + "  ·  " + state.detail();
            if (!text.contentEquals(detail.getText())) detail.setText(text);
        }
        postDelayed(tick, 500);
    }

    private void menu(SettingsOptions options) {
        if (!g.prefs.contains(Backup.TARGET)) {
            choose(g, () -> {});
            return;
        }
        boolean paused = g.prefs.getBoolean(Backup.PAUSE, false);
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, "相册备份");
        var buttons = g.box(false);
        g.pad(buttons, 16, 8);
        SheetMenu.addButton(g, buttons, "立即备份", true, () -> {
            dialog.dismiss();
            Backup.manual(g, Backup.CHECK);
        });
        SheetMenu.addButton(g, buttons, "同步相册", false, () -> {
            dialog.dismiss();
            Backup.manual(g, Backup.MERGE);
        });
        body.addView(buttons, -1, -2);
        actions = buttons;
        updateActions();
        dialog.setOnDismissListener(d -> {
            if (actions == buttons) actions = null;
        });

        var group = SheetMenu.group(g, body);
        addOption(dialog, group, "更换备份位置", R.drawable.ic_backup_busy, false,
                () -> choose(g, () -> {}));
        addOption(dialog, group, paused ? "继续备份" : "暂停备份",
                paused ? R.drawable.ic_play : R.drawable.ic_stop, false, () -> {
                    g.prefs.edit().remove(Backup.MODE).remove(BackupRestore.PATH)
                            .putBoolean(Backup.PAUSE, !paused).apply();
                    Backup.changed(g);
                });
        options.toggle(group, "使用移动数据备份", Backup.MOBILE, false,
                () -> Backup.changed(g), R.drawable.ic_mobile_data);
        addOption(dialog, SheetMenu.group(g, body), "关闭备份", R.drawable.ic_close, true,
                () -> Backup.target(g, null));
        g.showScrollable(dialog, body);
    }

    private void addOption(AppSheet dialog, LinearLayout group, String title, int icon,
            boolean danger, Runnable action) {
        var row = SheetMenu.row(g, title, g.menuDrawable(icon), danger);
        g.taps.bind(row, v -> {
            dialog.dismiss();
            action.run();
        });
        group.addView(row, -1, -2);
    }

    static void choose(Gallery g, Runnable selected) {
        var targets = SavedConnection.destinations(g);
        if (targets.isEmpty()) {
            var dialog = g.sheet();
            var body = g.sheetBody(dialog, "选择网络相册");
            var hint = g.label("请先在相册页添加网络相册", 15, false);
            g.pad(hint, 18, 16);
            body.addView(hint);
            g.showScrollable(dialog, body);
            return;
        }
        g.choose("选择网络相册", targets.stream().map(a -> a.label(g)).toArray(String[]::new),
                i -> g.menuDrawable(R.drawable.ic_cloud), i -> {
                    String key = targets.get(i).key();
                    g.security.access(key, () -> {
                        Backup.target(g, key);
                        selected.run();
                    });
                });
    }

    // 首页会过滤空相册，管理列表始终以已保存的备份目录为准。
    private void showAlbums() {
        BackupRestore.read(g, null, records -> {
            if (isAttachedToWindow()) showAlbums(records);
        });
    }

    private void showAlbums(java.util.Map<String, BackupRestore.Summary> records) {
        var paths = new java.util.ArrayList<>(Backup.albums(g.prefs));
        if (paths.isEmpty()) return;
        paths.sort(String.CASE_INSENSITIVE_ORDER);
        var dialog = g.sheet();
        var panel = g.sheetBody(dialog, "备份相册");
        var body = g.box(true);
        panel.addView(body, -1, -2);
        for (String path : paths) {
            var card = SheetMenu.group(g, body);
            var row = g.box(false);
            row.setPadding(g.dp(16), g.dp(14), g.dp(4), g.dp(14));
            row.addView(albumLabels(path), new LayoutParams(0, -2, 1));
            var remove = g.button(R.drawable.ic_remove, "关闭备份：" + path, () ->
                    g.security.access(path, () -> {
                        if (!dialog.isShowing()) return;
                        Backup.disable(g, path);
                        body.removeView(card);
                        if (body.getChildCount() == 0) dialog.dismiss();
                        g.toast("已关闭该相册备份，文件已保留");
                    }));
            g.tint(remove, Screen.MUTED);
            g.pad(remove, 13, 13);
            row.addView(remove, g.dp(48), g.dp(48));
            card.addView(row, -1, -2);

            // 全部释放后首页可能已没有该相册，设置页仍保留恢复入口。
            var released = records.get(Backup.source(g.prefs, path));
            if (released == null || released.count() == 0) continue;
            g.divider(card, 16);
            var restore = g.box(false);
            g.pad(restore, 16, 8);
            restore.setMinimumHeight(g.dp(48));
            var action = g.label(BackupRestore.LABEL, 15, true);
            action.setTextColor(Screen.BLUE);
            g.menuIcon(action, g.menuDrawable(R.drawable.ic_restore), false);
            restore.addView(action, new LayoutParams(0, -2, 1));
            var count = g.label(released.count() + " 项", Screen.CAPTION, false);
            count.setTextColor(Screen.MUTED);
            restore.addView(count);
            g.feedback(restore);
            g.taps.bind(restore, v -> g.security.access(path, () -> {
                if (!dialog.isShowing()) return;
                dialog.dismiss();
                BackupRestore.confirm(g, path, released);
            }));
            card.addView(restore, -1, -2);
        }
        g.showScrollable(dialog, panel);
    }

    private LinearLayout albumLabels(String path) {
        var labels = g.box(true);
        var title = g.label(BackupAlbums.name(g.prefs, path), Screen.BODY, true);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(title, -1, -2);
        var location = g.label(path, Screen.CAPTION, false);
        location.setTextColor(Screen.MUTED);
        location.setPadding(0, g.dp(3), 0, g.dp(8));
        location.setSingleLine();
        location.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        labels.addView(location, -1, -2);
        var status = g.label("", Screen.CAPTION, true);
        new BackupCaption(g.prefs, status).bind(path, "");
        labels.addView(status, -1, -2);
        return labels;
    }

    private void messages() {
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, "备份消息");
        var list = SheetMenu.group(g, body);
        for (String line : Backup.messages(g.prefs).split("\n")) {
            var text = g.label(line, 15, false);
            text.setLineSpacing(g.dp(3), 1);
            g.pad(text, 16, 14);
            if (list.getChildCount() > 0) g.divider(list, 16);
            list.addView(text, -1, -2);
        }
        g.showScrollable(dialog, body);
    }
}
