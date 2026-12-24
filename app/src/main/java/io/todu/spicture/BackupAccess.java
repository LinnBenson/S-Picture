package io.todu.spicture;

import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.Set;

/** 后台只登记等待授权的相册。选择目录和系统媒体确认都必须由用户主动发起。 */
final class BackupAccess {
    private static final String WAITING = "backupWriteVolume:";
    private static final String FILES = "backupWriteFiles:";

    static String volume(SharedPreferences prefs, String path) {
        return prefs.getString(WAITING + path,
                prefs.getString("backupVolume:" + path, MediaStore.VOLUME_EXTERNAL_PRIMARY));
    }

    static boolean waiting(SharedPreferences prefs, String path) {
        return prefs.contains(WAITING + path);
    }

    static boolean filesOnly(SharedPreferences prefs, String path) {
        return !prefs.getStringSet(FILES + path, Set.of()).isEmpty();
    }

    static boolean uploadOnly(SharedPreferences prefs, String path) {
        return prefs.getBoolean("backupOnly:" + path, false);
    }

    static void clear(SharedPreferences.Editor edit, String path) {
        edit.remove("backupOnly:" + path).remove(WAITING + path).remove(FILES + path);
    }

    static void setMode(SharedPreferences.Editor edit, String path, String volume, boolean writable) {
        clear(edit, path);
        if (!writable) edit.putString(WAITING + path, volume).putBoolean("backupOnly:" + path, true);
    }

    static void waitFor(SharedPreferences prefs, String path, String volume, Set<String> files) {
        if (!Backup.albums(prefs).contains(path) || waiting(prefs, path)) return;
        var edit = prefs.edit().putString(WAITING + path, volume);
        if (!files.isEmpty()) edit.putStringSet(FILES + path, files);
        edit.apply();
        Backup.message(prefs, "「" + BackupAlbums.name(prefs, path) + "」需要写入授权，请在备份相册中处理", true);
    }

    static boolean needed(SharedPreferences prefs, AlbumAccess access, String path) {
        return waiting(prefs, path) || MediaDestination.custom(path)
                && access.folder(volume(prefs, path), path) == null;
    }

    static void enable(Gallery g, String path, String volume, java.util.function.Consumer<Boolean> enable) {
        if (!MediaDestination.custom(path) || new AlbumAccess(g).folder(volume, path) != null) {
            enable.accept(true);
            return;
        }
        g.prompt("允许访问此目录？", g.label("同步和恢复文件需要写入「" + path + "」。", 16, false),
                "选择目录", () -> {
                    AlbumAccess.request(g, volume, path, () -> enable.accept(true));
                    return true;
                }, null, "仅备份", () -> {
                    enable.accept(false);
                    return true;
                });
    }

    static void authorize(Gallery g, String path, Runnable done) {
        String volume = volume(g.prefs, path);
        String source = Backup.source(g.prefs, path);
        Runnable granted = () -> {
            if (!Backup.albums(g.prefs).contains(path) || !source.equals(Backup.source(g.prefs, path))) return;
            var edit = g.prefs.edit();
            clear(edit, path);
            edit.remove(Backup.STATUS + path).apply();
            done.run();
        };
        Runnable directory = () -> AlbumAccess.request(g, volume, path, granted);
        var files = g.prefs.getStringSet(FILES + path, Set.of());
        if (files.isEmpty()) {
            if (MediaDestination.custom(path) && new AlbumAccess(g).folder(volume, path) != null)
                granted.run();
            else directory.run();
            return;
        }
        // 下载根目录等位置无法获得目录树授权，允许只确认本次冲突的媒体。
        g.prompt("允许覆盖本机文件？", g.label("「" + path + "」有同名文件需要写入。可只授权这些文件，或选择目录供以后同步。", 16, false),
                "授权文件", () -> {
                    try {
                        var uris = new ArrayList<Uri>();
                        for (String file : files) uris.add(Uri.parse(file));
                        new Actions(g, null).confirm(MediaStore.createWriteRequest(g.getContentResolver(), uris), granted);
                    } catch (RuntimeException unavailable) {
                        g.toast("无法申请文件权限，请选择目录");
                    }
                    return true;
                }, null, "选择目录", () -> {
                    directory.run();
                    return true;
                });
    }

    // 手动同步前集中列出需要授权的目录。未处理的相册仍可上传。
    static void addRows(Gallery g, android.widget.LinearLayout group, Set<String> paths) {
        var access = new AlbumAccess(g);
        for (String path : paths) {
            if (!needed(g.prefs, access, path)) continue;
            var row = g.label("授权写入  " + path, 15, true);
            row.setTextColor(Screen.BLUE);
            g.pad(row, 16, 12);
            row.setMinimumHeight(g.dp(48));
            g.feedback(row);
            g.taps.bind(row, v -> g.security.access(path, () -> authorize(g, path, () -> {
                row.setEnabled(false);
                row.setText("已授权  " + path);
            })));
            group.addView(row, -1, -2);
        }
    }
}
