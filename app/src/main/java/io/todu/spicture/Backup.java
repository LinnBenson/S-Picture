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
    static final String MODE = "backupMode";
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

    static boolean discover(SharedPreferences prefs) {
        return prefs.getString(SESSION, "").equals(prefs.getString("backupDiscovery", null));
    }

    static boolean enabled(SharedPreferences prefs) {
        return prefs.contains(TARGET) && !prefs.getBoolean(PAUSE, false) &&
                (VaultBackup.enabled(prefs) || discover(prefs) || !albums(prefs).isEmpty() || prefs.getInt(MODE, AUTO) == MERGE);
    }

    static void target(Context context, String key) {
        var prefs = prefs(context);
        var edit = prefs.edit().putString(TARGET, key).remove(PAUSE).remove(MODE).remove(BackupRestore.PATH);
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
        var edit = g.prefs.edit().remove(MODE).remove(BackupRestore.PATH)
                .putString("backupVolume:" + path, volume);
        BackupAccess.setMode(edit, path, volume, writable);
        // 同一目标重新启用时沿用成功记录，但不追溯停用期间的删除和文件改名。
        String source = "backupSource:" + path;
        if (!g.prefs.contains(source)) edit.putString(source, UUID.randomUUID().toString());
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
        BackupAccess.clear(edit, path);
        BackupAlbums.exclusion(g.prefs, edit, path, true);
        BackupJob.clearReleased(g, source(g.prefs, path));
        if (selected.isEmpty() || path.equals(g.prefs.getString(BackupRestore.PATH, null)))
            edit.remove(MODE).remove(BackupRestore.PATH);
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
        if (mode == MERGE) {
            String target = g.prefs.getString(TARGET, null);
            var selected = albums(g.prefs);
            if (target == null) return;
            var details = g.box(true);
            SheetMenu.detail(g, details, R.drawable.ic_cloud, tr(R.string.ui_sync_both_ways_with) + g.title(target) + tr(R.string.ui_skip_files_removed_to_free_up));
            SheetMenu.detail(g, details, R.drawable.ic_folder,
                    tr(R.string.ui_new_albums_go_to_dcim_s));
            SheetMenu.detail(g, details, R.drawable.ic_edit,
                    g.prefs.getBoolean(SERVER_FIRST, false)
                            ? tr(R.string.ui_server_files_replace_local_files_with)
                            : tr(R.string.ui_local_files_replace_server_files_with));
            SheetMenu.detail(g, details, R.drawable.ic_trash, tr(R.string.ui_deleting_a_local_file_can_also));
            BackupAccess.addRows(g, details, selected);
            g.prompt(tr(R.string.ui_sync_albums), details, tr(R.string.ui_start_sync), () -> {
                if (!target.equals(g.prefs.getString(TARGET, null)) || !selected.equals(albums(g.prefs))
                        || BackupJob.releasing != null) g.toast(tr(R.string.ui_backup_status_changed_try_again));
                else if (allowManual(g)) enqueue(g, MERGE);
                return true;
            }, null);
            return;
        }
        enqueue(g, mode);
    }

    private static void enqueue(Gallery g, int mode) {
        BackupRetry.now(g.prefs);
        g.prefs.edit().putInt(MODE, mode).remove(PAUSE).remove(BackupRestore.PATH).apply();
        changed(g);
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
