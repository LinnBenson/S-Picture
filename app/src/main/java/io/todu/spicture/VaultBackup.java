package io.todu.spicture;

import android.app.KeyguardManager;
import android.content.*;
import java.io.*;
import java.util.UUID;

/** 加密备份的开关、待同步标记和本机删除队列。关闭开关不删除远端数据。 */
final class VaultBackup {
    static final String FOLDER = "ns_EncryptedPhotoAlbum";
    static final String KEY = "vaultBackupKey", ID = "vaultBackupId";
    static final String REVISION = "vaultBackupRevision";
    static final String STATUS = Backup.STATUS + "vault", DIRTY = "vaultBackupChange";

    static boolean enabled(SharedPreferences prefs) {
        return prefs.contains(KEY);
    }

    static boolean secure(Context context) {
        return context.getSystemService(KeyguardManager.class).isDeviceSecure();
    }

    static boolean allowed(Context context) {
        return secure(context) && AlbumCredential.enabled(context.getSharedPreferences("album_security", 0));
    }

    static SharedPreferences.Editor clear(SharedPreferences.Editor edit) {
        return edit.remove(KEY).remove(ID).remove(STATUS).remove(DIRTY);
    }

    static void disable(Context context) {
        var prefs = Backup.prefs(context);
        if (!enabled(prefs)) return;
        clear(prefs.edit()).apply();
        BackupJob.configure(context);
    }

    static synchronized void changed(Gallery g) {
        if (!enabled(g.prefs)) return;
        g.prefs.edit().putString(DIRTY, UUID.randomUUID().toString()).remove(STATUS).apply();
        g.runOnUiThread(() -> BackupJob.request(g.getApplicationContext()));
    }

    // 同步完成与本机新操作可能落在不同线程，只清除这轮实际处理的标记。
    static synchronized void finish(SharedPreferences prefs, String change, boolean success) {
        if (!enabled(prefs) || !java.util.Objects.equals(change, prefs.getString(DIRTY, null))) return;
        var edit = prefs.edit().putInt(STATUS, success ? Backup.DONE : Backup.ERROR);
        if (success) edit.remove(DIRTY);
        edit.apply();
    }

    static File pending(Context context, String id) {
        return new File(new File(context.getNoBackupFilesDir(), "vault-removed"), id);
    }

    // 原件移出相册和登记待删除记录由一次同卷改名完成。只要目录仍在，离线删除就能重试。
    static synchronized void remove(Gallery g, VaultStore.Entry entry) throws IOException {
        String id = g.prefs.getString(ID, null);
        if (id == null) {
            entry.remove();
            return;
        }
        File queue = pending(g, id);
        if (!queue.isDirectory() && !queue.mkdirs()) throw new IOException();
        File marker = new File(queue, entry.directory().getName());
        if (!entry.data().isFile() || !entry.directory().renameTo(marker)) throw new IOException();
        discard(marker);
    }

    static synchronized void discard(File directory) throws IOException {
        for (String name : new String[]{"content", "info"}) {
            File part = new File(directory, name);
            if (part.exists() && !part.delete()) throw new IOException();
        }
    }
}
