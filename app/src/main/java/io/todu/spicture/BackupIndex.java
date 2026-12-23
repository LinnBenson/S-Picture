package io.todu.spicture;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import java.util.*;

/** 文件发布成功后才更新记录。任务中断时，下一轮从未完成的文件继续。 */
final class BackupIndex implements AutoCloseable {
    record Copy(String uri, String name, long size, long generation, String volumeVersion,
            long fileModified, long remoteTime, String remoteTag) {
        // 只比较前后两次都能取得的字段。旧记录和新增的版本字段先建立基准。
        boolean remoteEdited(Server.Entry entry) {
            if (!name.equals(entry.name())) return false;
            return remoteTime > 0 && entry.time() > 0 && remoteTime != entry.time()
                    || remoteTag != null && entry.tag() != null && !remoteTag.equals(entry.tag());
        }

        boolean needsCheck(Server.Entry entry) {
            return entry != null && !entry.directory() && (entry.size() != size || remoteEdited(entry)
                    || remoteTime <= 0 && entry.time() > 0 || remoteTag == null && entry.tag() != null);
        }

        // 收藏等媒体库属性也会改变代次，只有原件大小或修改时间发生变化才覆盖同名副本。
        boolean edited(Media item, String version) {
            return volumeVersion.equals(version) && (size != item.size
                    || fileModified > 0 && item.fileModified > 0 && fileModified != item.fileModified);
        }
    }
    private final SQLiteDatabase db;

    BackupIndex(Context context) {
        db = context.openOrCreateDatabase("album-backup.db", Context.MODE_PRIVATE, null);
        initialize(db);
    }

    private static synchronized void initialize(SQLiteDatabase db) {
        if (db.getVersion() >= 3) return;
        db.beginTransaction();
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS copies (source TEXT, uri TEXT, name TEXT, bytes INTEGER,"
                    + " generation INTEGER, version TEXT, PRIMARY KEY(source, uri))");
            if (db.getVersion() == 0)
                db.execSQL("ALTER TABLE copies ADD COLUMN modified INTEGER DEFAULT 0");
            db.execSQL("CREATE TABLE IF NOT EXISTS released (source TEXT, name TEXT, bytes INTEGER, stamp INTEGER,"
                    + " tag TEXT, PRIMARY KEY(source, name))");
            // 本机恢复后，在写入索引的同一事务里撤销释放标记。
            db.execSQL("CREATE TRIGGER IF NOT EXISTS restored AFTER INSERT ON copies BEGIN "
                    + "DELETE FROM released WHERE source=NEW.source AND name=NEW.name; END");
            db.execSQL("ALTER TABLE copies ADD COLUMN remote_time INTEGER DEFAULT 0");
            db.execSQL("ALTER TABLE copies ADD COLUMN remote_tag TEXT");
            db.setVersion(3);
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
            prefs.edit().putString("backupIndexSession", session).apply();
        }
    }

    Map<String, Copy> read(String source) {
        return read(source, null);
    }

    // 定时检查边读边筛选，不为整个相册额外保留一份索引映射。
    Map<String, Copy> read(String source, BackupTarget.Folder filter) {
        var copies = new HashMap<String, Copy>();
        String query = "SELECT uri,name,bytes,generation,version,modified,remote_time,remote_tag FROM copies WHERE source=?";
        try (var rows = db.rawQuery(query, new String[]{source})) {
            while (rows.moveToNext()) {
                String uri = rows.getString(0);
                var copy = new Copy(uri, rows.getString(1), rows.getLong(2), rows.getLong(3),
                        rows.getString(4), rows.getLong(5), rows.getLong(6), rows.getString(7));
                if (filter == null || copy.needsCheck(filter.entry(copy.name()))) copies.put(uri, copy);
            }
        }
        return copies;
    }

    boolean hasCopies(String source) {
        try (var rows = db.rawQuery("SELECT 1 FROM copies WHERE source=? LIMIT 1", new String[]{source})) {
            return rows.moveToFirst();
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
                remove(source, copy);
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
            for (var file : files)
                db.delete("released", "source=? AND name=?", new String[]{source, file.name()});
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

    void save(String source, Media item, String version, Server.Entry entry) {
        db.execSQL("INSERT OR REPLACE INTO copies VALUES(?,?,?,?,?,?,?,?,?)",
                new Object[]{source, item.uri.toString(), item.name, item.size, item.modified, version,
                        item.fileModified, entry.time(), entry.tag()});
    }

    // 初次关联已有远端相册时批量登记同名文件，避免逐项刷盘。
    void remember(String source, List<Media> existing, java.util.function.Function<Media, String> version,
            BackupTarget.Folder folder) {
        if (existing.isEmpty()) return;
        db.beginTransaction();
        try {
            for (var item : existing) save(source, item, version.apply(item), folder.entry(item.name));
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
