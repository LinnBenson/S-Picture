package io.todu.spicture;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import java.io.File;
import java.util.*;
import java.util.concurrent.FutureTask;

/** 发现新目录时只查询相册路径和卷名，避免为整个媒体库构造照片对象。 */
final class BackupAlbums {
    private static final String BASE = "DCIM/S Picture/";

    static String name(SharedPreferences prefs, String path) {
        return prefs.getString("albumName:" + path, new File(path).getName());
    }

    private static String disabled(SharedPreferences prefs) {
        return "backupDisabled:" + prefs.getString(Backup.TARGET, "");
    }

    // 同时记住路径和远端名称。即使本机目录已经为空，也不能在下次扫描中重新创建。
    static void exclusion(SharedPreferences prefs, SharedPreferences.Editor edit, String path, boolean off) {
        String key = disabled(prefs);
        var blocked = new HashSet<>(prefs.getStringSet(key, Set.of()));
        String name = name(prefs, path);
        String previous = prefs.getString("backupFolder:" + Backup.source(prefs, path), name);
        for (String value : List.of(path, name, previous)) {
            if (off) blocked.add(value);
            else blocked.remove(value);
        }
        edit.putStringSet(key, blocked).remove("backupImport:" + Backup.source(prefs, path));
    }

    static Set<String> discover(Context context, BackupTarget target, BackupRun stopped) throws Exception {
        var prefs = Backup.prefs(context);
        var selected = new HashSet<>(Backup.albums(prefs));
        var missing = new HashSet<>(target.directories().keySet());
        var blocked = prefs.getStringSet(disabled(prefs), Set.of());
        missing.removeAll(blocked);
        for (String path : selected) {
            missing.remove(name(prefs, path));
            // 本机刚改名时，旧名字仍在服务器根目录里。
            String source = Backup.source(prefs, path);
            missing.remove(prefs.getString("backupFolder:" + source, null));
        }
        if (missing.isEmpty() || stopped.getAsBoolean()) return selected;
        var volumes = new HashMap<String, String>();
        var paths = new HashMap<String, String>();
        var args = Media.queryArgs(null);
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE);
        try (var rows = context.getContentResolver().query(MediaStore.Files.getContentUri("external"),
                new String[]{"relative_path", "volume_name"}, args, stopped.query)) {
            if (rows == null) throw new IllegalStateException();
            while (rows.moveToNext()) {
                if ((rows.getPosition() & 255) == 0 && stopped.getAsBoolean()) return selected;
                String path = rows.getString(0);
                if (path == null || volumes.putIfAbsent(path, rows.getString(1)) != null) continue;
                String name = name(prefs, path);
                if (blocked.contains(path) || prefs.contains(Backup.RESUME + path)) {
                    missing.remove(name);
                    continue;
                }
                if (!missing.contains(name)) continue;
                // 同名时优先沿用应用的保存目录，其他路径按固定顺序选择。
                paths.merge(name, path, (a, b) -> a.equals(BASE + name + "/")
                        || !b.equals(BASE + name + "/") && a.compareTo(b) < 0 ? a : b);
            }
        }
        missing.removeIf(name -> {
            String path = paths.getOrDefault(name, BASE + name + "/");
            return blocked.contains(path) || prefs.contains(Backup.RESUME + path);
        });
        if (missing.isEmpty()) return selected;
        // 空相册也尝试建立实体目录。分区存储拒绝时，首个文件由 MediaStore 连同目录一起创建。
        File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
        for (String name : missing) {
            if (stopped.getAsBoolean()) return selected;
            if (!paths.containsKey(name)) {
                File folder = new File(dcim, "S Picture/" + name);
                if (!folder.isDirectory()) folder.mkdirs();
            }
        }
        // 与设置页的启停操作串行，避免扫描结束时覆盖用户的新选择。
        var register = new FutureTask<Set<String>>(() -> {
            if (stopped.getAsBoolean()) return selected;
            var edit = prefs.edit();
            for (String name : missing) {
                String path = paths.getOrDefault(name, BASE + name + "/");
                if (!selected.add(path)) continue;
                edit.putString("backupVolume:" + path, volumes.getOrDefault(path, MediaStore.VOLUME_EXTERNAL_PRIMARY));
                String id = prefs.getString("backupSource:" + path, null);
                if (id == null) {
                    id = UUID.randomUUID().toString();
                    edit.putString("backupSource:" + path, id);
                }
                // 登记后若被浏览打断，下次仍要完成首次双向同步。
                edit.putBoolean("backupImport:" + prefs.getString(Backup.SESSION, "") + ":" + id, true);
                edit.remove(Backup.STATUS + path);
            }
            edit.putStringSet(Backup.ALBUMS, selected).apply();
            BackupJob.ensureWatch(context);
            return selected;
        });
        new Handler(Looper.getMainLooper()).post(register);
        return register.get();
    }
}
