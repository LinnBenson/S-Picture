package io.todu.spicture;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import java.io.File;
import java.util.*;
import java.util.concurrent.FutureTask;

/** 发现新目录时只查询相册路径和卷名，避免为整个媒体库构造照片对象。 */
final class BackupAlbums {
    private static final String BASE = MediaDestination.BASE;

    static String name(SharedPreferences prefs, String path) {
        return prefs.getString("albumName:" + path, new File(path).getName());
    }

    // 同时占用当前名称和上次发布的目录，避免离线改名期间另一册接管原目录。
    static Set<String> conflicts(SharedPreferences prefs) {
        var owners = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        var conflicts = new HashSet<String>();
        for (String path : Backup.albums(prefs)) {
            String name = name(prefs, path);
            String prior = prefs.getString("backupFolder:" + Backup.source(prefs, path), name);
            for (String folder : List.of(name, prior)) {
                String owner = owners.putIfAbsent(folder, path);
                if (owner != null && !owner.equals(path)) {
                    conflicts.add(path);
                    conflicts.add(owner);
                }
            }
        }
        return conflicts;
    }

    static boolean taken(SharedPreferences prefs, String path, String folder) {
        for (String other : Backup.albums(prefs)) {
            if (path.equals(other)) continue;
            if (folder.equalsIgnoreCase(name(prefs, other)) || folder.equalsIgnoreCase(
                    prefs.getString("backupFolder:" + Backup.source(prefs, other), null))) return true;
        }
        return false;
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
        edit.putStringSet(key, blocked);
    }

    record Candidate(String name, String volume, boolean create) {}

    // 只收集根目录名和本机映射。轮到该目录时再列文件，清单随当前相册一起释放。
    static Map<String, Candidate> discover(Context context, BackupTarget target, BackupRun stopped) throws Exception {
        var prefs = Backup.prefs(context);
        var selected = new HashSet<>(Backup.albums(prefs));
        var missing = new HashSet<>(target.directories());
        var reserved = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var duplicates = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (String name : missing) if (!reserved.add(name)) duplicates.add(name);
        reserved.clear();
        var blocked = prefs.getStringSet(disabled(prefs), Set.of());
        missing.removeAll(blocked);
        for (String path : selected) {
            reserved.add(name(prefs, path));
            // 本机刚改名时，旧名字仍在服务器根目录里。
            String source = Backup.source(prefs, path);
            reserved.add(prefs.getString("backupFolder:" + source, name(prefs, path)));
        }
        missing.removeIf(name -> reserved.contains(name) || duplicates.contains(name));
        if (missing.isEmpty() || stopped.getAsBoolean()) return Map.of();
        var volumes = new HashMap<String, String>();
        var paths = new HashMap<String, String>();
        var args = Media.queryArgs(null);
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE);
        try (var rows = context.getContentResolver().query(MediaStore.Files.getContentUri("external"),
                new String[]{"relative_path", "volume_name"}, args, stopped.query)) {
            if (rows == null) throw new IllegalStateException();
            while (rows.moveToNext()) {
                if ((rows.getPosition() & 255) == 0 && stopped.getAsBoolean()) return Map.of();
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
        if (missing.isEmpty()) return Map.of();
        var result = new LinkedHashMap<String, Candidate>();
        for (String name : missing) {
            String path = paths.getOrDefault(name, BASE + name + "/");
            if (selected.contains(path)) continue;
            String volume = volumes.getOrDefault(path, MediaStore.VOLUME_EXTERNAL_PRIMARY);
            result.put(path, new Candidate(name, volume, !paths.containsKey(name)));
        }
        return result;
    }

    // 多个新相册合并写入一次，避免每发现一个目录就复制全部已选路径。
    static Set<String> register(Context context, Map<String, Candidate> group, BackupRun stopped) throws Exception {
        if (group.isEmpty() || stopped.getAsBoolean()) return Set.of();
        for (var candidate : group.values()) {
            if (candidate.create()) MediaDestination.ensureFolder(candidate.name());
        }
        var prefs = Backup.prefs(context);
        var register = new FutureTask<Set<String>>(() -> {
            if (stopped.getAsBoolean()) return Set.of();
            var blocked = prefs.getStringSet(disabled(prefs), Set.of());
            var selected = new HashSet<>(Backup.albums(prefs));
            var added = new HashSet<String>();
            var edit = prefs.edit();
            for (var pair : group.entrySet()) {
                String path = pair.getKey();
                var candidate = pair.getValue();
                if (blocked.contains(path) || blocked.contains(candidate.name())
                        || prefs.contains(Backup.RESUME + path) || !selected.add(path)) continue;
                edit.putString("backupVolume:" + path, candidate.volume());
                if (!prefs.contains("backupSource:" + path))
                    edit.putString("backupSource:" + path, UUID.randomUUID().toString());
                edit.remove(Backup.STATUS + path);
                added.add(path);
            }
            if (!added.isEmpty()) {
                edit.putStringSet(Backup.ALBUMS, selected).apply();
                BackupJob.ensureWatch(context);
            }
            return added;
        });
        new Handler(Looper.getMainLooper()).post(register);
        return register.get();
    }
}
