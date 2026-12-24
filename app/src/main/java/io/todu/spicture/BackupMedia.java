package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.*;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.LongSparseArray;
import java.util.*;

/** 备份队列串行比对各卷。只读取路径、编号和代次，删除和移出通过数量变化识别。 */
final class BackupMedia {
    private static final class Album {
        int count, own;
        long latest;
        boolean changed;
    }

    private record Download(String path, long generation) {}

    // 仅供下一轮媒体通知去重。进程退出或缓存已满时，多核对一次相册即可。
    private static final Map<String, LongSparseArray<Download>> downloads = new HashMap<>();

    static synchronized void published(Uri uri, String path, long generation) {
        var entries = downloads.computeIfAbsent(MediaStore.getVolumeName(uri), key -> new LongSparseArray<>());
        if (entries.size() < 4096) entries.put(ContentUris.parseId(uri), new Download(path, generation));
    }

    private final Set<String> changed = new HashSet<>();
    private final SharedPreferences prefs;
    private final SharedPreferences.Editor pending;

    BackupMedia(Context context, Set<String> paths, Map<String, String> versions, BackupRun run) {
        prefs = Backup.prefs(context);
        pending = prefs.edit();
        if (paths.isEmpty()) return;
        if (!versions.keySet().equals(prefs.getStringSet("backupVolumes", Set.of())))
            changed.addAll(paths);
        pending.putStringSet("backupVolumes", new HashSet<>(versions.keySet()));
        for (var pair : versions.entrySet()) {
            if (run.getAsBoolean()) return;
            readVolume(context, pair.getKey(), pair.getValue(), paths, run);
        }
    }

    private void readVolume(Context context, String volume, String version, Set<String> paths, BackupRun run) {
        String prefix = "backupMedia:" + volume + ":";
        long generation = MediaStore.getGeneration(context, volume);
        long last = prefs.getLong(prefix + "generation", -1);
        if (!Objects.equals(version, prefs.getString(prefix + "version", null)) || generation < last)
            changed.addAll(paths);
        else if (generation == last && paths.equals(prefs.getStringSet(prefix + "paths", Set.of()))) return;

        var albums = new HashMap<String, Album>();
        for (String path : paths) albums.put(path, new Album());
        var own = downloads.get(volume);
        var args = Media.queryArgs(null);
        // 大批量选择时避免超过 SQLite 的参数数量限制。
        if (paths.size() <= 500) {
            String key = ContentResolver.QUERY_ARG_SQL_SELECTION;
            String slots = String.join(",", Collections.nCopies(paths.size(), "?"));
            args.putString(key, args.getString(key) + " AND relative_path IN (" + slots + ")");
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, paths.toArray(new String[0]));
        }
        try (var rows = context.getContentResolver().query(MediaStore.Files.getContentUri(volume),
                new String[]{"relative_path", "_id", "generation_modified"}, args, run.query)) {
            if (rows == null) throw new IllegalStateException(tr(R.string.ui_media_query_failed));
            while (rows.moveToNext()) {
                if (run.getAsBoolean()) return;
                String path = rows.getString(0);
                var album = albums.get(path);
                if (album == null) continue;
                album.count++;
                long modified = rows.getLong(2);
                album.latest = Math.max(album.latest, modified);
                if (modified <= last) continue;
                var item = own == null ? null : own.get(rows.getLong(1));
                if (item != null && item.generation == modified && item.path.equals(path)) album.own++;
                else album.changed = true;
            }
        }
        for (var pair : albums.entrySet()) {
            String path = pair.getKey();
            var album = pair.getValue();
            String key = prefix + path;
            if (album.changed || album.count - album.own != prefs.getInt(key, -1)
                    || album.latest < prefs.getLong(key + "latest", 0)) changed.add(path);
            pending.putInt(key, album.count).putLong(key + "latest", album.latest);
        }
        pending.putLong(prefix + "generation", generation).putString(prefix + "version", version)
                .putStringSet(prefix + "paths", new HashSet<>(paths));
        downloads.remove(volume);
    }

    boolean changed(String path) {
        int status = prefs.getInt(Backup.STATUS + path, Backup.WAIT);
        return changed.contains(path) || status != Backup.DONE && status != Backup.ACCESS;
    }

    // 时间点取自查询之前，传输期间其它应用的写入留到下一轮处理。
    void finish() {
        pending.apply();
    }
}
