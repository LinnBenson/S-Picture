package io.todu.spicture;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import java.util.*;

/** 文件发布成功后才更新记录。任务中断时，下一轮从未完成的文件继续。 */
final class BackupIndex implements AutoCloseable {
    record Copy(String uri, String name, long size, long generation, String volumeVersion, long fileModified) {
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
        if (db.getVersion() > 0) return;
        db.beginTransaction();
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS copies (source TEXT, uri TEXT, name TEXT, bytes INTEGER,"
                    + " generation INTEGER, version TEXT, PRIMARY KEY(source, uri))");
            db.execSQL("ALTER TABLE copies ADD COLUMN modified INTEGER DEFAULT 0");
            db.setVersion(1);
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
            prefs.edit().putString("backupIndexSession", session).apply();
        }
    }

    Map<String, Copy> read(String source) {
        var copies = new HashMap<String, Copy>();
        String query = "SELECT uri,name,bytes,generation,version,modified FROM copies WHERE source=?";
        try (var rows = db.rawQuery(query, new String[]{source})) {
            while (rows.moveToNext()) {
                String uri = rows.getString(0);
                copies.put(uri, new Copy(uri, rows.getString(1), rows.getLong(2),
                        rows.getLong(3), rows.getString(4), rows.getLong(5)));
            }
        }
        return copies;
    }

    void save(String source, Media item, String version) {
        db.execSQL("INSERT OR REPLACE INTO copies VALUES(?,?,?,?,?,?,?)",
                new Object[]{source, item.uri.toString(), item.name, item.size, item.modified, version, item.fileModified});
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
