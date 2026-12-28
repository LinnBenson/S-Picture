package io.todu.spicture;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import java.util.*;

/** 文件发布成功后才更新记录。任务中断时，下一轮从未完成的文件继续。 */
final class BackupIndex implements AutoCloseable {
    record Copy(String uri, String name, long size, long generation, String volumeVersion) {}

    private final SQLiteDatabase db;

    BackupIndex(Context context) {
        db = context.openOrCreateDatabase("album-backup.db", Context.MODE_PRIVATE, null);
        initialize(db);
    }

    private static synchronized void initialize(SQLiteDatabase db) {
        if (db.getVersion() >= 7) return;
        db.beginTransaction();
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS copies (source TEXT, uri TEXT, name TEXT, bytes INTEGER,"
                    + " generation INTEGER, version TEXT, PRIMARY KEY(source, uri))");
            db.execSQL("CREATE TABLE IF NOT EXISTS released (source TEXT, name TEXT, bytes INTEGER, stamp INTEGER,"
                    + " tag TEXT, PRIMARY KEY(source, name))");
            // 本机恢复后，在写入索引的同一事务里撤销释放标记。
            db.execSQL("CREATE TRIGGER IF NOT EXISTS restored AFTER INSERT ON copies BEGIN "
                    + "DELETE FROM released WHERE source=NEW.source AND name=NEW.name; END");
            db.execSQL("CREATE INDEX IF NOT EXISTS copies_uri ON copies(uri)");
            // 历史跨册记录无法确定哪个目录仍归本机管理。撤销歧义基准，重新核对后再登记。
            db.execSQL("DELETE FROM copies WHERE (uri,version) IN "
                    + "(SELECT uri,version FROM copies GROUP BY uri,version HAVING COUNT(*)>1)");
            // 旧版编辑器另存同名文件会更换媒体地址。先排除释放项，再保留最后写入的成功记录。
            db.execSQL("DELETE FROM copies WHERE EXISTS (SELECT 1 FROM released r "
                    + "WHERE r.source=copies.source AND r.name=copies.name)");
            db.execSQL("DELETE FROM copies WHERE rowid NOT IN (SELECT MAX(rowid) FROM copies GROUP BY source,name)");
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS copies_name ON copies(source,name)");
            db.execSQL("CREATE TRIGGER IF NOT EXISTS released_copy AFTER INSERT ON released BEGIN "
                    + "DELETE FROM copies WHERE source=NEW.source AND name=NEW.name; END");
            // 媒体地址只在同一媒体库版本内有效。移动成功后只解除旧关联，不删除服务器文件。
            db.execSQL("CREATE TRIGGER IF NOT EXISTS moved_copy AFTER INSERT ON copies BEGIN "
                    + "DELETE FROM copies WHERE uri=NEW.uri AND version=NEW.version AND source<>NEW.source; END");
            // 旧版释放记录没有媒体地址，无法反查曾经跨册移动的文件。只保护可能关联的旧基准。
            db.execSQL("CREATE TABLE IF NOT EXISTS unconfirmed (source TEXT, uri TEXT, PRIMARY KEY(source,uri))");
            db.execSQL("INSERT OR IGNORE INTO unconfirmed SELECT source,uri FROM copies "
                    + "WHERE source<>(SELECT MIN(source) FROM released) OR source<>(SELECT MAX(source) FROM released)");
            db.execSQL("CREATE TRIGGER IF NOT EXISTS confirm_copy AFTER INSERT ON copies BEGIN "
                    + "DELETE FROM unconfirmed WHERE source=NEW.source AND uri=NEW.uri; END");
            db.execSQL("CREATE TRIGGER IF NOT EXISTS forget_copy AFTER DELETE ON copies BEGIN "
                    + "DELETE FROM unconfirmed WHERE source=OLD.source AND uri=OLD.uri; END");
            db.setVersion(7);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    BackupIndex(Context context, String session) {
        this(context);
        // 目标不变时跳过全表清理。只在首次使用或更换目标后回收旧记录。
        var prefs = Backup.prefs(context);
        if (!session.equals(prefs.getString("backupIndexSession", null))) {
            db.execSQL("DELETE FROM copies WHERE source NOT LIKE ?", new String[]{session + ":%"});
            db.delete("released", "source NOT LIKE ?", new String[]{session + ":%"});
            prefs.edit().putString("backupIndexSession", session).remove("backupMaintenance").apply();
        }
    }

    Map<String, Copy> read(String source) {
        var copies = new HashMap<String, Copy>();
        String query = "SELECT uri,name,bytes,generation,version FROM copies WHERE source=?";
        try (var rows = db.rawQuery(query, new String[]{source})) {
            while (rows.moveToNext()) {
                String uri = rows.getString(0);
                var copy = new Copy(uri, rows.getString(1), rows.getLong(2), rows.getLong(3),
                        rows.getString(4));
                copies.put(uri, copy);
            }
        }
        return copies;
    }

    private static final long RETENTION = java.util.concurrent.TimeUnit.DAYS.toMillis(30);

    static boolean expired(android.content.SharedPreferences prefs, String source) {
        long since = prefs.getLong("backupDisabledAt:" + source, Long.MAX_VALUE);
        return since <= System.currentTimeMillis() - RETENTION;
    }

    // 只在目标切换或周期维护时清理。仍有关联的删除基准和释放标记不按时间过期。
    void maintain(android.content.SharedPreferences prefs, String session, Set<String> volumes) {
        if (!session.equals(prefs.getString(Backup.SESSION, null))) return;
        long elapsed = System.currentTimeMillis() - prefs.getLong("backupMaintenance", 0);
        if (elapsed >= 0 && elapsed < java.util.concurrent.TimeUnit.DAYS.toMillis(1)) return;
        // 同名替换可能由 SQLite 隐式删除旧行，周期回收未触发删除器的迁移标记。
        db.execSQL("DELETE FROM unconfirmed WHERE NOT EXISTS (SELECT 1 FROM copies c "
                + "WHERE c.source=unconfirmed.source AND c.uri=unconfirmed.uri)");
        var edit = prefs.edit().remove("backupDiscovery");
        var active = new HashSet<String>();
        var paths = Backup.albums(prefs);
        for (String path : paths) active.add(Backup.source(prefs, path));
        // 升级前停用的相册没有时间戳，从首次发现时开始保留，不能按文件拍摄时间裁剪。
        try (var rows = db.rawQuery("SELECT source FROM copies UNION SELECT source FROM released", null)) {
            while (rows.moveToNext()) {
                String id = rows.getString(0);
                String key = "backupDisabledAt:" + id;
                if (!active.contains(id) && !prefs.contains(key)) edit.putLong(key, System.currentTimeMillis());
            }
        }
        for (String key : prefs.getAll().keySet()) {
            if (key.startsWith("backupMedia:")) {
                int split = key.indexOf(':', "backupMedia:".length());
                if (split < 0 || !volumes.contains(key.substring("backupMedia:".length(), split))) {
                    edit.remove(key);
                    continue;
                }
                String field = key.substring(split + 1);
                if (field.equals("paths")) {
                    var known = new HashSet<>(prefs.getStringSet(key, Set.of()));
                    if (known.retainAll(paths)) edit.putStringSet(key, known);
                }
                if (field.endsWith("/") && !paths.contains(field)
                        || field.endsWith("/latest") && !paths.contains(field.substring(0, field.length() - 6)))
                    edit.remove(key);
            }
            if (key.startsWith("backupTime:") || key.startsWith("backupImport:")) edit.remove(key);
            if (key.startsWith("backupFolder:") && !key.startsWith("backupFolder:" + session + ":"))
                edit.remove(key);
            if (!key.startsWith("backupDisabledAt:")) continue;
            String id = key.substring("backupDisabledAt:".length());
            if (!id.startsWith(session + ":") || active.contains(id)) edit.remove(key);
            else if (expired(prefs, id)) {
                db.delete("copies", "source=?", new String[]{id});
                clearReleased(id);
                edit.remove("backupFolder:" + id).remove(key);
            }
        }
        edit.putLong("backupMaintenance", System.currentTimeMillis()).apply();
    }

    // 旧版本迁移后仅在媒体库中重新见到原件时解除保护。缺项只排除下载，不传播删除。
    Set<String> unconfirmed(String source, List<Media> items, Map<String, Copy> copies,
            java.util.function.Function<Media, String> version) {
        var pending = new HashSet<String>();
        try (var rows = db.rawQuery("SELECT uri FROM unconfirmed WHERE source=?", new String[]{source})) {
            while (rows.moveToNext()) pending.add(rows.getString(0));
        }
        if (pending.isEmpty()) return pending;
        db.beginTransaction();
        try {
            for (var item : items) {
                String uri = item.uri.toString();
                var old = copies.get(uri);
                if (item.trash || !pending.contains(uri) || old == null || !old.name().equals(item.name)
                        || !old.volumeVersion().equals(version.apply(item))) continue;
                db.delete("unconfirmed", "source=? AND uri=?", new String[]{source, uri});
                pending.remove(uri);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return pending;
    }

    Set<String> releasedNames(String source) {
        var names = new HashSet<String>();
        try (var rows = db.rawQuery("SELECT name FROM released WHERE source=?", new String[]{source})) {
            while (rows.moveToNext()) names.add(rows.getString(0));
        }
        return names;
    }

    // 通过媒体地址定位跨目录移动前的记录，避免逐张扫描其他相册。
    record Origin(String source, Copy copy) {}

    // 先批量筛掉没有历史副本的新文件。真正移动之前仍需在保护范围内复核唯一来源。
    Set<String> knownUris(List<Media> items, Map<String, Copy> originals) {
        var result = new HashSet<String>();
        for (int first = 0; first < items.size(); first += 300) {
            var args = new ArrayList<String>();
            for (var item : items.subList(first, Math.min(first + 300, items.size()))) {
                String uri = item.uri.toString();
                if (!originals.containsKey(uri)) args.add(uri);
            }
            if (args.isEmpty()) continue;
            String sql = "SELECT uri FROM copies WHERE uri IN (" + String.join(",", Collections.nCopies(args.size(), "?")) + ")";
            try (var rows = db.rawQuery(sql, args.toArray(new String[0]))) {
                while (rows.moveToNext()) result.add(rows.getString(0));
            }
        }
        return result;
    }

    Origin origin(String uri, String version) {
        try (var row = db.rawQuery("SELECT source,name,bytes,generation,version "
                + "FROM copies WHERE uri=? AND version=? LIMIT 2", new String[]{uri, version})) {
            if (row.getCount() != 1 || !row.moveToFirst()) return null;
            return new Origin(row.getString(0), new Copy(uri, row.getString(1), row.getLong(2),
                    row.getLong(3), row.getString(4)));
        }
    }

    // 先在一个事务内换掉上传索引。系统确认框期间即使进程退出，也不会误删服务器副本。
    void release(String source, List<Copy> copies, Map<String, Server.Entry> entries) {
        db.beginTransaction();
        try {
            for (var copy : copies) {
                var entry = entries.get(copy.name());
                db.execSQL("INSERT OR REPLACE INTO released VALUES(?,?,?,?,?)",
                        new Object[]{source, copy.name(), entry.size(), entry.time(), entry.tag()});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // 系统取消删除时只撤销本批标记，之前成功释放的文件仍需保留。
    void cancelRelease(String source, List<Copy> files) {
        db.beginTransaction();
        try {
            for (var file : files) {
                // 只在释放标记尚存时撤销。同名文件已经重新登记时不能覆盖新记录。
                db.execSQL("INSERT OR IGNORE INTO copies(source,uri,name,bytes,generation,version) "
                        + "SELECT ?,?,?,?,?,? WHERE EXISTS (SELECT 1 FROM released WHERE source=? AND name=?)"
                        + " AND NOT EXISTS (SELECT 1 FROM copies WHERE uri=? AND version=?)",
                        new Object[]{source, file.uri(), file.name(), file.size(), file.generation(),
                                file.volumeVersion(), source, file.name(), file.uri(), file.volumeVersion()});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    void clearReleased(String source) {
        if (source == null) db.delete("released", null, null);
        else db.delete("released", "source=?", new String[]{source});
    }

    Map<String, BackupRestore.Summary> releasedSummary(String source) {
        var result = new HashMap<String, BackupRestore.Summary>();
        String where = source == null ? "" : " WHERE source=?";
        try (var rows = db.rawQuery("SELECT source,count(*),sum(bytes) FROM released" + where
                + " GROUP BY source", source == null ? null : new String[]{source})) {
            while (rows.moveToNext())
                result.put(rows.getString(0), new BackupRestore.Summary(rows.getLong(1), rows.getLong(2)));
        }
        return result;
    }

    void collectReleased(String source, BackupTarget.Folder folder, Set<String> names) {
        try (var rows = db.rawQuery("SELECT name,bytes,stamp,tag FROM released WHERE source=?",
                new String[]{source})) {
            while (rows.moveToNext()) {
                String name = rows.getString(0);
                var entry = folder.entry(name);
                if (entry != null && entry.size() == rows.getLong(1) && entry.time() == rows.getLong(2)
                        && Objects.equals(entry.tag(), rows.getString(3))) names.add(name);
            }
        }
    }

    // 跨相册移动的两条索引变更同时提交，避免同一媒体地址被两个相册认领。
    void relocate(Origin origin, String source, Media item, String version) {
        db.beginTransaction();
        try {
            remove(origin.source(), origin.copy());
            save(source, item, version);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    void save(String source, Media item, String version) {
        // 显式列名保留旧库的历史记录，无需为移除版本字段重建整张表。
        db.execSQL("INSERT OR REPLACE INTO copies(source,uri,name,bytes,generation,version) VALUES(?,?,?,?,?,?)",
                new Object[]{source, item.uri.toString(), item.name, item.size, item.modified, version});
    }

    // 初次关联已有远端相册时批量登记同名文件，避免逐项刷盘。
    void remember(String source, List<Media> existing, java.util.function.Function<Media, String> version) {
        if (existing.isEmpty()) return;
        db.beginTransaction();
        try {
            for (var item : existing) save(source, item, version.apply(item));
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // 只清理本机旧记录，停用期间的变化不能触发服务器删除。
    void forget(String source, List<Copy> obsolete) {
        if (obsolete.isEmpty()) return;
        db.beginTransaction();
        try {
            for (var copy : obsolete) remove(source, copy);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    void remove(String source, Copy copy) {
        db.delete("copies", "source=? AND uri=?", new String[]{source, copy.uri()});
    }

    @Override public void close() {
        db.close();
    }
}
