package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** 只保存相册引用。每次重新关联都用新的索引，旧目标的删除记录不能带到新目标。 */
final class Backup {
    static final String TARGET = "backupTarget", MOBILE = "backupMobile", PAUSE = "backupPause";
    static final String ALBUMS = "backupAlbums", SESSION = "backupSession";
    private static final int MESSAGE_LIMIT = 100;
    static final String MESSAGES = "backupMessages", UNREAD_ERROR = "backupUnreadError";
    static final int AUTO = 0, CHECK = 1, MERGE = 2, RESTORE = 3;
    static final String SERVER_FIRST = "backupServerFirst";
    static final String MODE = "backupMode", SYNC_PATH = "backupSyncPath";
    static final String RESUME = "backupResume:";
    static final String STATUS = "backupStatus:";

    // 进度不写入偏好文件，只有设置页可见时才刷新进度条。
    record Progress(int percent, String detail) {}
    static volatile Progress progress;
    static final int WAIT = 0, BUSY = 1, DONE = 2, ERROR = 3, ACCESS = 4;

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("gallery", Context.MODE_PRIVATE);
    }

    static Set<String> albums(SharedPreferences prefs) {
        return prefs.getStringSet(ALBUMS, Set.of());
    }

    static String source(SharedPreferences prefs, String path) {
        return prefs.getString(SESSION, "") + ":" + prefs.getString("backupSource:" + path, "");
    }

    static boolean enabled(SharedPreferences prefs) {
        return prefs.contains(TARGET) && !prefs.getBoolean(PAUSE, false) &&
                (VaultBackup.enabled(prefs) || !albums(prefs).isEmpty() || prefs.getInt(MODE, AUTO) == MERGE);
    }

    static void target(Context context, String key) {
        var prefs = prefs(context);
        var edit = prefs.edit().putString(TARGET, key).remove(PAUSE).remove(MODE).remove(SYNC_PATH).remove(BackupRestore.PATH);
        if (!java.util.Objects.equals(key, prefs.getString(TARGET, null))) {
            if (prefs.contains(TARGET)) BackupJob.clearReleased(context, null);
            VaultBackup.clear(edit);
            edit.putString(SESSION, UUID.randomUUID().toString()).remove("backupDiscovery");
        }
        if (key == null) {
            for (String path : albums(prefs)) BackupAccess.clear(edit, path);
            edit.remove(ALBUMS);
        }
        edit.apply();
        changed(context);
    }

    static void toggle(Gallery g, String path) {
        var selected = new HashSet<>(albums(g.prefs));
        if (!selected.contains(path) && VaultBackup.FOLDER.equalsIgnoreCase(BackupAlbums.name(g.prefs, path))) {
            g.toast(tr(R.string.ui_this_folder_is_reserved_for_encrypted));
            return;
        }
        if (selected.contains(path)) {
            disable(g, path);
            g.render();
            return;
        }
        String volume = AlbumAccess.volume(g, path);
        String session = g.prefs.getString(SESSION, null);
        BackupAccess.enable(g, path, volume, writable -> {
            if (session == null || !session.equals(g.prefs.getString(SESSION, null))
                    || !g.prefs.contains(TARGET) || !volume.equals(AlbumAccess.volume(g, path))) return;
            enable(g, path, volume, writable);
        });
    }

    private static void enable(Gallery g, String path, String volume, boolean writable) {
        var selected = new HashSet<>(albums(g.prefs));
        if (!selected.add(path)) return;
        if (BackupAlbums.taken(g.prefs, path, BackupAlbums.name(g.prefs, path))) {
            g.toast(tr(R.string.ui_album_name_already_exists));
            return;
        }
        var edit = g.prefs.edit().remove(MODE).remove(SYNC_PATH).remove(BackupRestore.PATH)
                .putString("backupVolume:" + path, volume);
        BackupAccess.setMode(edit, path, volume, writable);
        // 同一目标重新启用时沿用成功记录，但不追溯停用期间的删除和文件改名。
        String source = "backupSource:" + path;
        String previous = source(g.prefs, path);
        // 所有相册都停用时不会有定时任务，重新启用也要核对保留期。
        if (!g.prefs.contains(source) || BackupIndex.expired(g.prefs, previous)
                || BackupAlbums.taken(g.prefs, path, g.prefs.getString("backupFolder:" + previous, "")))
            edit.putString(source, UUID.randomUUID().toString());
        else edit.remove("backupDisabledAt:" + previous);
        BackupAlbums.exclusion(g.prefs, edit, path, false);
        edit.putStringSet(ALBUMS, selected).remove(STATUS + path).apply();
        changed(g);
        g.render();
    }

    // 设置页按保存的路径解除关联，空目录也能移除。保留文件和索引供以后重新启用。
    static void disable(Gallery g, String path) {
        var selected = new HashSet<>(albums(g.prefs));
        if (!selected.remove(path)) return;
        var edit = g.prefs.edit().putStringSet(ALBUMS, selected).remove(STATUS + path)
                .putString(RESUME + path, UUID.randomUUID().toString());
        edit.putLong("backupDisabledAt:" + source(g.prefs, path), System.currentTimeMillis());
        BackupAccess.clear(edit, path);
        BackupAlbums.exclusion(g.prefs, edit, path, true);
        BackupJob.clearReleased(g, source(g.prefs, path));
        if (selected.isEmpty() || path.equals(g.prefs.getString(BackupRestore.PATH, null))
                || path.equals(g.prefs.getString(SYNC_PATH, null)))
            edit.remove(MODE).remove(SYNC_PATH).remove(BackupRestore.PATH);
        edit.apply();
        changed(g);
    }

    static boolean manualNetwork(Gallery g) {
        if (g.prefs.getBoolean(MOBILE, false)) return true;
        var network = g.getSystemService(ConnectivityManager.class);
        var caps = network.getNetworkCapabilities(network.getActiveNetwork());
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
    }

    static boolean allowManual(Gallery g) {
        if (manualNetwork(g)) return true;
        g.toast(tr(R.string.ui_connect_to_wi_fi_to_back));
        return false;
    }

    static void manual(Gallery g, int mode) {
        if (BackupJob.releasing != null) {
            g.toast(tr(R.string.ui_wait_until_space_has_been_freed));
            return;
        }
        if (!allowManual(g)) return;
        if (mode == MERGE) confirmSync(g, null);
        else enqueue(g, mode, null);
    }

    static boolean albumReady(Gallery g, String path, String source) {
        if (!Backup.albums(g.prefs).contains(path) || !source.equals(Backup.source(g.prefs, path))) {
            g.toast(tr(R.string.ui_album_changed_try_again));
        } else if (BackupAlbums.conflicts(g.prefs).contains(path)) {
            g.toast(tr(R.string.ui_album_name_already_exists));
        } else if (g.prefs.getBoolean(Backup.PAUSE, false)) {
            g.toast(tr(R.string.ui_resume_backup_first));
        } else if (g.release != null || BackupJob.releasing != null || BackupTrash.awaitingConfirmation()
                || g.prefs.getInt(Backup.MODE, Backup.AUTO) != Backup.AUTO) {
            g.toast(tr(R.string.ui_wait_for_the_current_task));
        } else return true;
        return false;
    }

    static void syncAlbum(Gallery g, String path) {
        if (albumReady(g, path, source(g.prefs, path)) && allowManual(g))
            confirmSync(g, path);
    }

    private static void confirmSync(Gallery g, String path) {
        String target = g.prefs.getString(TARGET, null);
        if (target == null) return;
        String id = path == null ? null : source(g.prefs, path);
        var selected = path == null ? albums(g.prefs) : Set.of(path);
        var details = g.box(true);
        SheetMenu.detail(g, details, R.drawable.ic_cloud, tr(R.string.ui_sync_both_ways_with)
                + g.title(target) + tr(R.string.ui_skip_files_removed_to_free_up));
        if (path == null)
            SheetMenu.detail(g, details, R.drawable.ic_folder, tr(R.string.ui_new_albums_in_pictures));
        SheetMenu.detail(g, details, R.drawable.ic_edit, g.prefs.getBoolean(SERVER_FIRST, false)
                ? tr(R.string.ui_server_files_replace_local_files_with)
                : tr(R.string.ui_local_files_replace_server_files_with));
        SheetMenu.detail(g, details, R.drawable.ic_trash, tr(R.string.ui_deleting_a_local_file_can_also));
        BackupAccess.addRows(g, details, selected);
        String title = path == null ? tr(R.string.ui_sync_albums) : g.title(path);
        g.prompt(title, details, tr(R.string.ui_start_sync), () -> {
            if (path != null && !albumReady(g, path, id)) return true;
            if (!target.equals(g.prefs.getString(TARGET, null)) || BackupJob.releasing != null
                    || path == null && !selected.equals(albums(g.prefs)))
                g.toast(tr(R.string.ui_backup_status_changed_try_again));
            else if (allowManual(g)) enqueue(g, MERGE, path);
            return true;
        }, null);
    }

    static void enqueue(Gallery g, int mode, String path) {
        BackupRetry.now(g.prefs);
        var edit = g.prefs.edit().putInt(MODE, mode).remove(PAUSE).remove(BackupRestore.PATH);
        if (path == null) {
            edit.remove(SYNC_PATH).apply();
            changed(g);
        } else {
            // 范围和任务类型一并保存，断网重试时不扩大到其他相册。
            progress = null;
            edit.putString(SYNC_PATH, path).remove(STATUS + path).apply();
            BackupJob.configure(g);
        }
    }

    static void changed(Context context) {
        var prefs = prefs(context);
        progress = null;
        var edit = prefs.edit();
        for (String path : albums(prefs)) edit.remove(STATUS + path);
        edit.apply();
        BackupJob.configure(context);
    }

    static String timestamp() {
        return new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT)
                .format(new java.util.Date()) + "   ";
    }

    // 消息只在应用内展示，不记录地址、凭据、原始异常或文件名。
    static synchronized void message(SharedPreferences prefs, String text, boolean error) {
        String old = prefs.getString(MESSAGES, "");
        StringBuilder result = new StringBuilder(timestamp()).append(text);
        // 新消息排在最前，直接截取其余 99 条，避免逐条拆分再拼接。
        int end = -1;
        for (int i = 1; i < MESSAGE_LIMIT; i++) {
            end = old.indexOf('\n', end + 1);
            if (end < 0) break;
        }
        if (!old.isEmpty()) result.append('\n').append(old, 0, end < 0 ? old.length() : end);
        // 记录最近一条未读错误的位置。错误被挤出消息列表时，红点也随之消失。
        var edit = prefs.edit().putString(MESSAGES, result.toString());
        int position = prefs.getInt(UNREAD_ERROR, 0);
        if (error) edit.putInt(UNREAD_ERROR, 1);
        else if (position >= MESSAGE_LIMIT) edit.remove(UNREAD_ERROR);
        else if (position > 0) edit.putInt(UNREAD_ERROR, position + 1);
        edit.apply();
    }

    static synchronized String messages(SharedPreferences prefs) {
        String messages = prefs.getString(MESSAGES, "");
        String notice = prefs.getString(BackupRetry.NOTICE, null);
        prefs.edit().remove(UNREAD_ERROR).remove(BackupRetry.UNREAD).apply();
        if (notice != null) return messages.isEmpty() ? notice : notice + "\n" + messages;
        return messages.isEmpty() ? tr(R.string.ui_no_messages) : messages;
    }
}
