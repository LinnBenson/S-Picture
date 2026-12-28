package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.text.format.Formatter;
import java.util.Map;
import java.util.function.Consumer;

/** 菜单只读取释放数量和大小，实际恢复前再核对服务器文件。 */
final class BackupRestore {
    static final String PATH = "backupRestorePath";
    static final int LABEL = R.string.ui_restore_removed_files;

    record Summary(long count, long bytes) {}

    static void read(Gallery g, String path, Consumer<Map<String, Summary>> show) {
        String source = path == null ? null : Backup.source(g.prefs, path);
        g.io.execute(() -> {
            Map<String, Summary> summaries;
            try (var db = new BackupIndex(g)) {
                summaries = db.releasedSummary(source);
            } catch (RuntimeException unavailable) {
                // 索引读取失败时仍可使用相册菜单中的其他操作。
                summaries = Map.of();
            }
            var result = summaries;
            g.runOnUiThread(() -> {
                if (!g.isDestroyed() && !g.isFinishing() && g.foreground()) show.accept(result);
            });
        });
    }

    static void confirm(Gallery g, String path, Summary summary) {
        String source = Backup.source(g.prefs, path);
        if (!Backup.albumReady(g, path, source)) return;
        if (MediaDestination.custom(path) && new AlbumAccess(g).folder(
                BackupAccess.volume(g.prefs, path), path) == null) {
            AlbumAccess.request(g, BackupAccess.volume(g.prefs, path), path, () -> {
                if (Backup.albumReady(g, path, source)) showConfirmation(g, path, summary, source);
            });
            return;
        }
        showConfirmation(g, path, summary, source);
    }

    private static void showConfirmation(Gallery g, String path, Summary summary, String source) {
        String text = tr(R.string.ui_freed, BackupAlbums.name(g.prefs, path),
                summary.count(), Formatter.formatFileSize(AppLanguage.context(), summary.bytes()));
        g.prompt(tr(R.string.ui_restore_removed_title), g.label(text, 16, false), tr(R.string.ui_restore), () -> {
            if (!Backup.albumReady(g, path, source) || !Backup.allowManual(g)) return true;
            g.prefs.edit().putString(PATH, path).putInt(Backup.MODE, Backup.RESTORE)
                    .remove(Backup.STATUS + path).apply();
            BackupJob.configure(g);
            g.toast(tr(R.string.ui_restore_scheduled));
            return true;
        }, null);
    }
}
