package io.todu.spicture;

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
        String state = paused ? "已暂停" : switch (status) {
                    case Backup.DONE -> "备份完成";
                    case Backup.BUSY -> "备份中";
                    case Backup.ERROR -> "备份出错";
                    case Backup.ACCESS -> "等待写入授权";
                    default -> "等待备份";
                };
        // 管理列表单独显示状态，首页仍将状态与数量合并。
        if (summary.isEmpty()) {
            if (state.contentEquals(count.getText())) return;
            int color = status == Backup.ERROR ? Screen.DANGER : status == Backup.DONE
                    ? 0xff23765e : status == Backup.BUSY ? Screen.BLUE : Screen.MUTED;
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
