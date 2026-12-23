package io.todu.spicture;

import android.text.format.Formatter;
import java.util.Map;
import java.util.function.Consumer;

/** 菜单只读取释放数量和大小，实际恢复前再核对服务器文件。 */
final class BackupRestore {
    static final String PATH = "backupRestorePath";
    static final String LABEL = "恢复已释放文件";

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
        if (!ready(g, path, source)) return;
        if (MediaDestination.needsAccess(path)) {
            g.prompt("需要所有文件管理权限", g.label("授权后可将文件恢复到原目录。", 16, false),
                    "去授权", () -> {
                        FileAccess.open(g);
                        return true;
                    }, null);
            return;
        }
        String text = "「" + BackupAlbums.name(g.prefs, path) + "」已释放 " + summary.count()
                + " 项，约 " + Formatter.formatFileSize(g, summary.bytes()) + "。\n只下载缺少的文件，跳过本机同名文件。";
        g.prompt(LABEL + "？", g.label(text, 16, false), "恢复", () -> {
            if (!ready(g, path, source) || !Backup.allowManual(g)) return true;
            g.prefs.edit().putString(PATH, path).putInt(Backup.MODE, Backup.RESTORE)
                    .remove(Backup.STATUS + path).apply();
            BackupJob.configure(g);
            g.toast("已安排恢复");
            return true;
        }, null);
    }

    private static boolean ready(Gallery g, String path, String source) {
        if (!Backup.albums(g.prefs).contains(path) || !source.equals(Backup.source(g.prefs, path))) {
            g.toast("相册已变更，请重试");
        } else if (g.prefs.getBoolean(Backup.PAUSE, false)) {
            g.toast("请先继续备份");
        } else if (g.release != null || BackupJob.releasing != null
                || g.prefs.getInt(Backup.MODE, Backup.AUTO) != Backup.AUTO) {
            g.toast("请等当前任务结束");
        } else return true;
        return false;
    }
}
