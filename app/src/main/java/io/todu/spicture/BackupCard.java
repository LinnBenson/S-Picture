package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

/** 备份提示只更新卡片和消息箱，不替换设置页或打断前台操作。 */
final class BackupCard extends LinearLayout implements SharedPreferences.OnSharedPreferenceChangeListener {
    private final Gallery g;
    private final SettingsOptions options;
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
        this.options = options;
        setOrientation(VERTICAL);
        setBackground(g.shape(AppTheme.color(0xffdeedfb, 0xff1c354e), Screen.CARD_RADIUS));
        var header = g.box(false);
        g.pad(header, 16, 16);
        var art = new ImageView(g);
        g.icon(art, R.drawable.backup_photos);
        art.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(art, g.dp(60), g.dp(54));
        var labels = g.box(true);
        g.pad(labels, 14, 0);
        labels.addView(g.label(tr(R.string.ui_album_backup), 18, true), -1, -2);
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
        g.taps.bind(header, view -> menu());
        addView(header, -1, -2);
        controls = g.box(true);
        controls.setPadding(0, 0, 0, g.dp(12));
        addView(controls, -1, -2);
        var row = g.box(false);
        row.setBackground(g.shape(AppTheme.color(0xaaffffff, 0xaa10151c), 12));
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
        var button = g.button(R.drawable.ic_backup_inbox, tr(R.string.ui_backup_messages), this::messages);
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
                || VaultBackup.KEY.equals(key) || Backup.UNREAD_ERROR.equals(key)
                || BackupRetry.COUNT.equals(key) || BackupRetry.NOTICE.equals(key) || BackupRetry.UNREAD.equals(key))) refresh();
    }

    private void refresh() {
        String key = g.prefs.getString(Backup.TARGET, null);
        var albums = Backup.albums(g.prefs);
        boolean vault = VaultBackup.enabled(g.prefs);
        int count = albums.size() + (vault ? 1 : 0);
        int done = 0;
        boolean busy = false, error = false;
        for (String path : albums) {
            int state = g.prefs.getInt(Backup.STATUS + path, Backup.WAIT);
            if (state == Backup.DONE) done++;
            if (state == Backup.BUSY) busy = true;
            if (state == Backup.ERROR || state == Backup.ACCESS) error = true;
        }
        if (vault) {
            int state = g.prefs.getInt(VaultBackup.STATUS, Backup.WAIT);
            if (state == Backup.DONE) done++;
            if (state == Backup.BUSY) busy = true;
            if (state == Backup.ERROR) error = true;
        }
        removeCallbacks(tick);
        boolean paused = g.prefs.getBoolean(Backup.PAUSE, false);
        int mode = g.prefs.getInt(Backup.MODE, Backup.AUTO);
        String title = key == null ? tr(R.string.ui_select_network_album) : g.title(key);
        if (!title.contentEquals(destination.getText())) destination.setText(title);
        boolean retrying = g.prefs.contains(BackupRetry.COUNT);
        error |= g.prefs.contains(BackupRetry.NOTICE);
        boolean ready = key != null && !busy && mode != Backup.RESTORE
                && (mode == Backup.AUTO || error || count == 0);
        summary.setEnabled(count > 0);
        canSync = ready;
        canBackup = ready && count > 0;
        updateActions();
        String status = paused ? tr(R.string.ui_paused) : count == 0
                ? mode == Backup.MERGE ? tr(R.string.ui_waiting_to_sync)
                : Backup.discover(g.prefs) ? tr(R.string.ui_discover_new_albums) : tr(R.string.ui_hold_an_album_to_enable_backup)
                : mode == Backup.RESTORE ? busy ? tr(R.string.ui_restoring) : tr(R.string.ui_waiting_to_restore)
                : busy ? mode == Backup.MERGE ? tr(R.string.ui_syncing) : tr(R.string.ui_backup_active)
                : error ? tr(R.string.ui_backup_incomplete) : mode == Backup.MERGE ? tr(R.string.ui_waiting_to_sync)
                : done == count ? tr(R.string.ui_backup_complete) : tr(R.string.ui_waiting_for_backup);
        if (retrying && !busy && !paused && mode != Backup.RESTORE)
            status = tr(error ? R.string.ui_backup_incomplete : R.string.ui_waiting_for_backup);
        controls.setVisibility(key == null ? GONE : VISIBLE);
        boolean complete = !retrying && !paused && !busy && !error && count > 0
                && mode == Backup.AUTO && done == count;
        g.icon(statusIcon, busy ? R.drawable.ic_backup_busy : error ? R.drawable.ic_backup_error
                : complete ? R.drawable.ic_backup_done : R.drawable.ic_backup_wait);
        g.tint(statusIcon, error && !busy ? Screen.DANGER : complete ? AppTheme.color(0xff23765e, 0xff86dabc) : Screen.BLUE);
        detail.setTextColor(error && !busy ? Screen.DANGER : Screen.MUTED);
        detail.setText(count == 0 ? status : status + "  ·  " + tr(R.string.ui_album_count, count));
        progress.setVisibility(busy ? VISIBLE : GONE);
        if (busy) updateProgress();
        dot.setVisibility(g.prefs.contains(Backup.UNREAD_ERROR) || g.prefs.contains(BackupRetry.UNREAD) ? VISIBLE : GONE);
    }

    private void updateProgress() {
        var state = Backup.progress;
        progress.setProgress(state == null ? 0 : state.percent());
        if (state != null) {
            String action = switch (g.prefs.getInt(Backup.MODE, Backup.AUTO)) {
                case Backup.RESTORE -> tr(R.string.ui_restoring);
                case Backup.MERGE -> tr(R.string.ui_syncing);
                default -> tr(R.string.ui_backup_active);
            };
            String text = action + "  ·  " + state.detail();
            if (!text.contentEquals(detail.getText())) detail.setText(text);
        }
        postDelayed(tick, 500);
    }

    private void menu() {
        if (!g.prefs.contains(Backup.TARGET)) {
            choose(g, () -> {});
            return;
        }
        boolean paused = g.prefs.getBoolean(Backup.PAUSE, false);
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, tr(R.string.ui_album_backup));
        var buttons = g.box(false);
        g.pad(buttons, 16, 8);
        SheetMenu.addButton(g, buttons, tr(R.string.ui_back_up_now), true, () -> {
            dialog.dismiss();
            Backup.manual(g, Backup.CHECK);
        });
        SheetMenu.addButton(g, buttons, tr(R.string.ui_sync_action), false, () -> {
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
        addOption(dialog, group, tr(R.string.ui_change_backup_location), R.drawable.ic_backup_busy, false,
                () -> choose(g, () -> {}));
        addOption(dialog, group, paused ? tr(R.string.ui_resume_backup) : tr(R.string.ui_pause_backup),
                paused ? R.drawable.ic_play : R.drawable.ic_stop, false, () -> {
                    g.prefs.edit().remove(Backup.MODE).remove(BackupRestore.PATH)
                            .putBoolean(Backup.PAUSE, !paused).apply();
                    Backup.changed(g);
                });
        options.toggle(group, tr(R.string.ui_back_up_over_mobile_data), Backup.MOBILE, false,
                () -> Backup.changed(g), R.drawable.ic_mobile_data, false);
        priority(group);
        var encrypted = options.switchRow(group, tr(R.string.ui_back_up_encrypted_album), R.drawable.ic_lock, false);
        encrypted.setChecked(VaultBackup.enabled(g.prefs));
        encrypted.setOnCheckedChangeListener((v, checked) -> {
            if (checked == VaultBackup.enabled(g.prefs)) return;
            if (!checked) VaultBackup.disable(g);
            else {
                // 只有远端配置验证成功后才真正启用，滑动开关也要经过身份验证。
                encrypted.setChecked(false);
                dialog.dismiss();
                new VaultSetup(g).start();
            }
        });
        addOption(dialog, SheetMenu.group(g, body), tr(R.string.ui_turn_off_backup), R.drawable.ic_close, true,
                () -> Backup.target(g, null));
        g.showScrollable(dialog, body);
    }

    private void priority(LinearLayout group) {
        String title = tr(R.string.ui_overwrite_priority);
        String[] labels = {tr(R.string.ui_this_device), tr(R.string.ui_server)};
        var value = options.option(group, title, labels[g.prefs.getBoolean(Backup.SERVER_FIRST, false) ? 1 : 0],
                R.drawable.ic_edit, false);
        g.taps.bind((View) value.getParent(), v -> {
            int current = g.prefs.getBoolean(Backup.SERVER_FIRST, false) ? 1 : 0;
            g.sortSheet(title, labels, i -> i == 0 ? R.drawable.ic_folder : R.drawable.ic_cloud, current, i -> {
                if (i == current) return;
                Runnable save = () -> {
                    g.prefs.edit().putBoolean(Backup.SERVER_FIRST, i == 1).apply();
                    value.setText(labels[i]);
                    Backup.changed(g);
                };
                if (i == 0) save.run();
                else g.prompt(tr(R.string.ui_prefer_server_files), g.label(
                        tr(R.string.ui_during_backup_and_sync_server_files), 16, false),
                        tr(R.string.ui_use_server_files), () -> {
                            save.run();
                            return true;
                        }, null);
            });
        });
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
            var body = g.sheetBody(dialog, tr(R.string.ui_select_network_album));
            var hint = g.label(tr(R.string.ui_add_a_network_album_in_albums), 15, false);
            g.pad(hint, 18, 16);
            body.addView(hint);
            g.showScrollable(dialog, body);
            return;
        }
        g.choose(tr(R.string.ui_select_network_album), targets.stream().map(a -> a.label(g)).toArray(String[]::new),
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
        boolean vault = VaultBackup.enabled(g.prefs);
        if (paths.isEmpty() && !vault) return;
        paths.sort(String.CASE_INSENSITIVE_ORDER);
        var dialog = g.sheet();
        var panel = g.sheetBody(dialog, tr(R.string.ui_backup_albums));
        var body = g.box(true);
        panel.addView(body, -1, -2);
        if (vault) {
            var row = SheetMenu.row(g, g.title(VaultStore.TITLE), g.menuDrawable(R.drawable.ic_lock), false);
            g.taps.bind(row, v -> {
                dialog.dismiss();
                menu();
            });
            SheetMenu.group(g, body).addView(row, -1, -2);
        }
        var access = new AlbumAccess(g);
        for (String path : paths) {
            var card = SheetMenu.group(g, body);
            var row = g.box(false);
            row.setPaddingRelative(g.dp(16), g.dp(11), g.dp(4), g.dp(11));
            row.setMinimumHeight(g.dp(72));
            row.addView(albumLabels(path), new LayoutParams(0, -2, 1));
            var remove = g.button(R.drawable.ic_remove, tr(R.string.ui_disable_backup_for) + path, () ->
                    g.security.access(path, () -> {
                        if (!dialog.isShowing()) return;
                        Backup.disable(g, path);
                        body.removeView(card);
                        if (body.getChildCount() == 0) dialog.dismiss();
                        g.toast(tr(R.string.ui_backup_disabled_files_kept));
                    }));
            g.tint(remove, Screen.MUTED);
            g.pad(remove, 13, 13);
            row.addView(remove, g.dp(48), g.dp(48));
            card.addView(row, -1, -2);

            if (BackupAccess.needed(g.prefs, access, path)) {
                var grant = albumAction(card, R.string.ui_grant_write_action, R.drawable.ic_folder, 0);
                g.taps.bind(grant, v -> g.security.access(path, () -> {
                    if (!dialog.isShowing()) return;
                    BackupAccess.authorize(g, path, () -> {
                        dialog.dismiss();
                        g.prefs.edit().putBoolean("backupImport:" + Backup.source(g.prefs, path), true).apply();
                        BackupJob.configure(g);
                        g.toast(tr(R.string.ui_write_access_granted));
                    });
                }));
            }
            // 全部释放后首页可能已没有该相册，设置页仍保留恢复入口。
            var released = records.get(Backup.source(g.prefs, path));
            if (released == null || released.count() == 0) continue;
            var restore = albumAction(card, BackupRestore.LABEL, R.drawable.ic_restore, released.count());
            g.taps.bind(restore, v -> g.security.access(path, () -> {
                if (!dialog.isShowing()) return;
                dialog.dismiss();
                BackupRestore.confirm(g, path, released);
            }));
        }
        g.showScrollable(dialog, panel);
    }

    // 操作区和移除按钮分开，长译文可以换行，文件数量始终完整显示。
    private LinearLayout albumAction(LinearLayout card, int label, int icon, long count) {
        var row = g.box(false);
        row.setBaselineAligned(false);
        row.setMinimumHeight(g.dp(48));
        row.setBackground(g.shape(Screen.ACTIVE, 12));
        g.pad(row, 12, 8);
        g.feedback(row, 12, Screen.BLUE);
        var action = g.label(tr(label), 15, true);
        action.setTextColor(Screen.BLUE);
        action.setGravity(Gravity.CENTER_VERTICAL);
        g.menuIcon(action, g.menuDrawable(icon), false);
        action.setCompoundDrawablePadding(g.dp(8));
        row.addView(action, new LayoutParams(0, -2, 1));
        if (count > 0) {
            var badge = g.label(String.valueOf(count), Screen.CAPTION, true);
            badge.setContentDescription(count + tr(R.string.ui_item_unit));
            badge.setTextColor(Screen.BLUE);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(g.shape(Screen.SURFACE, 12));
            badge.setMinWidth(g.dp(28));
            badge.setMinHeight(g.dp(24));
            g.pad(badge, 8, 2);
            var params = new LayoutParams(-2, -2);
            params.setMarginStart(g.dp(8));
            row.addView(badge, params);
        }
        var lp = new LayoutParams(-1, -2);
        lp.setMargins(g.dp(8), 0, g.dp(8), g.dp(8));
        card.addView(row, lp);
        return row;
    }

    private LinearLayout albumLabels(String path) {
        var labels = g.box(true);
        var title = g.label(BackupAlbums.name(g.prefs, path), Screen.BODY, true);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        var status = g.label("", 12, true);
        status.setGravity(Gravity.CENTER);
        g.pad(status, 8, 4);
        new BackupCaption(g.prefs, status).bind(path, "");

        // 优先让相册名和状态同行。外屏或大字号下给过长的状态单独留一行。
        var heading = new LinearLayout(g) {
            @Override protected void onMeasure(int width, int height) {
                int available = MeasureSpec.getSize(width);
                int badge = status.getCompoundPaddingLeft() + status.getCompoundPaddingRight()
                        + (int) Math.ceil(status.getPaint().measureText(status.getText().toString()));
                boolean stack = available < badge + g.dp(108);
                setOrientation(stack ? VERTICAL : HORIZONTAL);
                var name = (LayoutParams) title.getLayoutParams();
                name.width = stack ? -1 : 0;
                name.weight = stack ? 0 : 1;
                var tag = (LayoutParams) status.getLayoutParams();
                tag.setMarginStart(stack ? 0 : g.dp(8));
                tag.topMargin = stack ? g.dp(5) : 0;
                super.onMeasure(width, height);
            }
        };
        heading.setBaselineAligned(false);
        heading.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        heading.addView(title, new LayoutParams(0, -2, 1));
        heading.addView(status, new LayoutParams(-2, -2));
        labels.addView(heading, -1, -2);
        var location = g.label(path, Screen.CAPTION, false);
        location.setTextColor(Screen.MUTED);
        location.setPadding(0, g.dp(3), 0, 0);
        location.setSingleLine();
        location.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        labels.addView(location, -1, -2);
        return labels;
    }

    private void messages() {
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, tr(R.string.ui_backup_messages));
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
