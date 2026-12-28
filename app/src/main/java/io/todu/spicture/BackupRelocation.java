package io.todu.spicture;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.provider.MediaStore;

/** 索引保存最后一次成功发布的位置。离线期间多次改名，只需把该位置改成当前名称。 */
final class BackupRelocation {
    private BackupRelocation() {}

    static boolean permitted(Context context, SharedPreferences prefs) {
        var network = context.getSystemService(ConnectivityManager.class);
        var caps = network.getNetworkCapabilities(network.getActiveNetwork());
        return caps != null && (prefs.getBoolean(Backup.MOBILE, false)
                || !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)));
    }

    // 独立处理改名，不占用浏览连接。失败时保留原索引，下一轮可以直接重试。
    static boolean attempt(Context app, String path, Uri uri, BackupRun run) throws Exception {
        var prefs = Backup.prefs(app);
        if (!Backup.enabled(prefs) || !Backup.albums(prefs).contains(path)
                || !permitted(app, prefs) || BackupRetry.remaining(prefs) > 0
                || run.getAsBoolean() || BackupJob.releasing != null) return false;
        var conflicts = BackupAlbums.conflicts(prefs);
        if (conflicts.contains(path)) return false;
        String source = Backup.source(prefs, path);
        String slot = "backupFolder:" + source;
        String folder = prefs.getString(slot, null);
        if (folder == null || prefs.contains(Backup.RESUME + path)) return false;
        try (var target = new BackupTarget(app, prefs.getString(Backup.TARGET, ""), run);
             var index = new BackupIndex(app)) {
            if (uri == null) {
                String name = BackupAlbums.name(prefs, path);
                if (folder.equals(name)) return true;
                if (!target.containsFolder(folder) || run.getAsBoolean()) return false;
                target.rename(folder, name);
                prefs.edit().putString(slot, name).apply();
                return true;
            }
            var item = current(app, uri);
            if (item == null || !item.path.equals(path)) return false;
            String version = MediaStore.getVersion(app, MediaStore.getVolumeName(uri));
            var origin = index.origin(uri.toString(), version);
            if (origin == null || origin.copy().size() != item.size
                    || !BackupJob.reserveOrigin(origin.source())
                    || !origin.equals(index.origin(uri.toString(), version))) return false;
            if (source.equals(origin.source()) && origin.copy().name().equals(item.name)) return true;
            String oldFolder = activeFolder(prefs, origin.source(), conflicts);
            if (oldFolder == null || !target.containsFolder(oldFolder)) return false;
            var from = target.open(oldFolder, false, false);
            var to = oldFolder.equals(folder) ? from : target.open(folder, false, false);
            from.lookup(origin.copy().name());
            to.lookup(item.name);
            if (run.getAsBoolean() || BackupJob.releasing != null || !permitted(app, prefs)) return false;
            var entry = from.moveTo(origin.copy(), to, item.name);
            if (entry == null) return false;
            index.relocate(origin, source, item, version);
            return true;
        }
    }

    private static String activeFolder(SharedPreferences prefs, String source, java.util.Set<String> conflicts) {
        for (String path : Backup.albums(prefs)) {
            if (!conflicts.contains(path) && Backup.source(prefs, path).equals(source) && !prefs.contains(Backup.RESUME + path)
                    && !path.equals(BackupJob.releasing)) return prefs.getString("backupFolder:" + source, null);
        }
        return null;
    }

    // 读取系统最终采用的文件名，包含系统为解决重名而追加的编号。
    private static Media current(Context app, Uri uri) {
        try (var row = app.getContentResolver().query(uri, new String[]{"_display_name", "relative_path",
                "_size", "mime_type", "generation_modified", "date_modified", "is_trashed", "is_pending"},
                null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getInt(6) != 0 || row.getInt(7) != 0) return null;
            var media = new Media(uri, row.getString(0), row.getString(1), row.getString(3),
                    0, row.getLong(2), 0, 0, false, false);
            media.modified = row.getLong(4);
            media.fileModified = row.getLong(5);
            return media;
        }
    }
}
