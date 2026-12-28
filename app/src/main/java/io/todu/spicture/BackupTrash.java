package io.todu.spicture;

import android.content.ContentUris;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.MediaStore;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.Set;

/** 只有手动同步可以发起系统回收站请求。后台没有前台窗口时等待用户返回。 */
final class BackupTrash {
    static final int REQUEST = 86;
    private static WeakReference<Gallery> foreground = new WeakReference<>(null);
    private static volatile BackupTrash pending;
    private final String session, syncPath;
    private final Set<String> albums;
    private final boolean serverFirst;
    private final List<Media> candidates = new ArrayList<>();
    private final Set<String> affected = new java.util.HashSet<>();
    private boolean showing;

    BackupTrash(SharedPreferences prefs, String syncPath) {
        this.syncPath = syncPath;
        session = prefs.getString(Backup.SESSION, "");
        albums = new java.util.HashSet<>(Backup.albums(prefs));
        serverFirst = prefs.getBoolean(Backup.SERVER_FIRST, false);
    }

    void include(String path) {
        albums.add(path);
    }

    void add(Media item) {
        // 控制系统请求大小，确认后重新核对余下的文件。
        affected.add(item.path);
        if (candidates.size() < 1000) candidates.add(item);
    }

    boolean needed() {
        return !candidates.isEmpty();
    }

    private boolean valid(SharedPreferences prefs) {
        return session.equals(prefs.getString(Backup.SESSION, null))
                && serverFirst == prefs.getBoolean(Backup.SERVER_FIRST, false)
                && albums.equals(Backup.albums(prefs)) && !prefs.getBoolean(Backup.PAUSE, false)
                && !prefs.contains(Backup.MODE);
    }

    static void resume(Gallery g) {
        if (g instanceof ShareReceiver) return;
        foreground = new WeakReference<>(g);
        if (pending != null) pending.show(g);
    }

    static void pause(Gallery g) {
        if (foreground.get() == g) foreground.clear();
    }

    static boolean awaitingConfirmation() {
        return pending != null;
    }

    static Set<String> pendingPaths() {
        var batch = pending;
        return batch == null ? Set.of() : Set.copyOf(batch.affected);
    }

    static void reset() {
        pending = null;
    }

    void request() {
        pending = this;
        Gallery g = foreground.get();
        if (g != null) show(g);
    }

    private void finish(Gallery g, int state) {
        var prefs = g.prefs;
        if (pending != this) return;
        pending = null;
        if (!session.equals(prefs.getString(Backup.SESSION, null))) return;
        var edit = prefs.edit();
        for (String path : affected) {
            String key = Backup.STATUS + path;
            if (prefs.getInt(key, Backup.WAIT) == Backup.ACCESS && !BackupAccess.waiting(prefs, path))
                edit.putInt(key, state);
        }
        edit.apply();
        // 确认成功时先让手动同步接管，避免自动备份抢先重建目录。
        new android.os.Handler(g.getMainLooper()).post(() -> BackupJob.resumePending(g));
    }

    // 按卷和媒体集合分组，避免逐张跨进程查询。只提交仍与计划完全相符的原始 URI。
    private void verify(Gallery g, List<Uri> uris) {
        var groups = new LinkedHashMap<Uri, List<Media>>();
        for (var item : candidates)
            groups.computeIfAbsent(ContentUris.removeId(item.uri), k -> new ArrayList<>()).add(item);
        String[] columns = {"_id", "_display_name", "relative_path", "_size", "generation_modified"};
        for (var group : groups.entrySet()) {
            var items = group.getValue();
            for (int start = 0; start < items.size(); start += 300) {
                if (pending != this) return;
                var batch = new LinkedHashMap<String, Media>();
                for (var item : items.subList(start, Math.min(start + 300, items.size())))
                    batch.put(Long.toString(ContentUris.parseId(item.uri)), item);
                String where = "_id IN (" + String.join(",", Collections.nCopies(batch.size(), "?")) + ")";
                try (var rows = g.getContentResolver().query(group.getKey(), columns, where,
                        batch.keySet().toArray(new String[0]), null)) {
                    if (rows == null) throw new IllegalStateException();
                    while (rows.moveToNext()) {
                        var item = batch.get(rows.getString(0));
                        if (item != null && item.name.equals(rows.getString(1)) && item.path.equals(rows.getString(2))
                                && item.size == rows.getLong(3) && item.modified == rows.getLong(4)) uris.add(item.uri);
                    }
                }
            }
        }
    }

    private void show(Gallery g) {
        if (showing || g.isDestroyed() || g.isFinishing()) return;
        if (!valid(g.prefs)) {
            finish(g, Backup.WAIT);
            return;
        }
        showing = true;
        // 用户切回前台时文件可能已被编辑或移动，不能用过期清单发起删除。
        g.io.execute(() -> {
            var uris = new ArrayList<Uri>();
            try {
                verify(g, uris);
                var intent = uris.isEmpty() ? null : MediaStore.createTrashRequest(g.getContentResolver(), uris, true);
                g.runOnUiThread(() -> {
                    if (pending != this) return;
                    if (foreground.get() != g) {
                        showing = false;
                        if (foreground.get() != null) show(foreground.get());
                        return;
                    }
                    try {
                        if (intent != null && valid(g.prefs)) {
                            g.startIntentSenderForResult(intent.getIntentSender(), REQUEST, null, 0, 0, 0);
                            return;
                        }
                    } catch (Exception unavailable) {
                        g.toast(AppLanguage.tr(R.string.ui_could_not_request_access));
                    }
                    finish(g, Backup.ERROR);
                });
            } catch (RuntimeException failure) {
                g.runOnUiThread(() -> {
                    finish(g, Backup.ERROR);
                    g.toast(AppLanguage.tr(R.string.ui_could_not_request_access));
                });
            }
        });
    }

    static void result(Gallery g, boolean accepted) {
        var batch = pending;
        if (batch == null) return;
        batch.finish(g, Backup.WAIT);
        if (!accepted || !batch.valid(g.prefs)) return;
        g.reload();
        Backup.enqueue(g, Backup.MERGE, batch.syncPath);
    }
}
