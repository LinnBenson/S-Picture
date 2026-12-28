package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.SharedPreferences;
import android.view.View;
import android.widget.TextView;

/** 只更新可见相册的数量行，状态变化无需重新绑定封面。 */
final class BackupCaption implements SharedPreferences.OnSharedPreferenceChangeListener,
        View.OnAttachStateChangeListener {
    private final SharedPreferences prefs;
    private final TextView count;
    private String key, summary;

    BackupCaption(SharedPreferences prefs, TextView count) {
        this.prefs = prefs;
        this.count = count;
        count.addOnAttachStateChangeListener(this);
    }

    void bind(String path, String summary) {
        this.summary = summary;
        key = path == null ? null : Backup.STATUS + path;
        if (key == null) {
            prefs.unregisterOnSharedPreferenceChangeListener(this);
            count.setText(summary);
        } else {
            if (count.isAttachedToWindow()) prefs.registerOnSharedPreferenceChangeListener(this);
            refresh();
        }
    }

    private void refresh() {
        boolean paused = prefs.getBoolean(Backup.PAUSE, false);
        int status = paused ? Backup.WAIT : prefs.getInt(key, Backup.WAIT);
        String state = paused ? tr(R.string.ui_paused) : switch (status) {
                    case Backup.DONE -> tr(R.string.ui_backup_complete);
                    case Backup.BUSY -> tr(key.equals(Backup.STATUS + prefs.getString(Backup.SYNC_PATH, null))
                            ? R.string.ui_syncing : R.string.ui_backing_up);
                    case Backup.ERROR -> tr(R.string.ui_backup_error);
                    case Backup.ACCESS -> tr(R.string.ui_waiting_for_write_access);
                    default -> tr(R.string.ui_waiting_for_backup);
                };
        // 管理列表单独显示状态，首页仍将状态与数量合并。
        if (summary.isEmpty()) {
            if (state.contentEquals(count.getText())) return;
            int color = status == Backup.ERROR ? Screen.DANGER : status == Backup.DONE
                    ? AppTheme.color(0xff23765e, 0xff86dabc) : status == Backup.BUSY ? Screen.BLUE : Screen.MUTED;
            int icon = switch (status) {
                case Backup.DONE -> R.drawable.ic_backup_done;
                case Backup.ERROR -> R.drawable.ic_backup_error;
                case Backup.BUSY -> R.drawable.ic_backup_busy;
                default -> R.drawable.ic_backup_wait;
            };
            var drawable = count.getContext().getDrawable(icon).mutate();
            drawable.setTint(color);
            int size = Math.round(16 * count.getResources().getDisplayMetrics().density);
            drawable.setBounds(0, 0, size, size);
            count.setCompoundDrawablesRelative(drawable, null, null, null);
            count.setCompoundDrawablePadding(size / 3);
            var background = new android.graphics.drawable.GradientDrawable();
            background.setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(color, 26));
            background.setCornerRadius(size * .55f);
            count.setBackground(background);
            count.setTextColor(color);
            count.setText(state);
            return;
        }
        String text = "[" + state + "] " + summary;
        if (!text.contentEquals(count.getText())) count.setText(text);
    }

    @Override public void onViewAttachedToWindow(View view) {
        if (key == null) return;
        prefs.registerOnSharedPreferenceChangeListener(this);
        refresh();
    }

    @Override public void onViewDetachedFromWindow(View view) {
        prefs.unregisterOnSharedPreferenceChangeListener(this);
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences prefs, String changed) {
        if (key != null && (key.equals(changed) || Backup.PAUSE.equals(changed))) refresh();
    }
}
