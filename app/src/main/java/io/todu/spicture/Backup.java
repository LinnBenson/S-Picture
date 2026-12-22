package io.todu.spicture;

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
    static final int AUTO = 0, CHECK = 1, MERGE = 2;
    static final String MODE = "backupMode";
    static final String RESUME = "backupResume:";
    static final String STATUS = "backupStatus:";

    // 进度不写入偏好文件，只有设置页可见时才刷新进度条。
    record Progress(int percent, String detail) {}
    static volatile Progress progress;
    static final int WAIT = 0, BUSY = 1, DONE = 2, ERROR = 3;

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("gallery", Context.MODE_PRIVATE);
    }

    static Set<String> albums(SharedPreferences prefs) {
        return prefs.getStringSet(ALBUMS, Set.of());
    }

    static boolean enabled(SharedPreferences prefs) {
        return prefs.contains(TARGET) && !prefs.getBoolean(PAUSE, false) && !albums(prefs).isEmpty();
    }

    static void target(Context context, String key) {
        var prefs = prefs(context);
        var edit = prefs.edit().putString(TARGET, key).remove(PAUSE).remove(MODE);
        if (!java.util.Objects.equals(key, prefs.getString(TARGET, null)))
            edit.putString(SESSION, UUID.randomUUID().toString());
        if (key == null) edit.remove(ALBUMS);
        edit.apply();
        changed(context);
    }

    static void toggle(Gallery g, String path) {
        var selected = new HashSet<>(albums(g.prefs));
        if (!selected.add(path)) {
            disable(g, path);
            g.render();
            return;
        }
        var media = g.albums.get(path);
        var edit = g.prefs.edit().remove(MODE);
        if (media != null && !media.isEmpty())
            edit.putString("backupVolume:" + path,
                    android.provider.MediaStore.getVolumeName(media.get(0).uri));
        // 同一目标重新启用时沿用成功记录，但不追溯停用期间的删除和文件改名。
        String source = "backupSource:" + path;
        if (!g.prefs.contains(source)) edit.putString(source, UUID.randomUUID().toString());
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
        if (selected.isEmpty()) edit.remove(MODE);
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
        g.toast("请连接 Wi-Fi 网络备份");
        return false;
    }

    static void manual(Gallery g, int mode) {
        if (BackupJob.releasing != null) {
            g.toast("请先完成空间释放");
            return;
        }
        if (!allowManual(g)) return;
        if (mode == MERGE) {
            String target = g.prefs.getString(TARGET, null);
            var selected = albums(g.prefs);
            if (target == null || selected.isEmpty()) return;
            String text = "将本机 " + selected.size() + " 个相册与「" + g.title(target)
                    + "」双向同步。两端补齐缺少的文件，大小不同或本机已编辑时以本机为准。";
            g.prompt("同步相册？", g.label(text, 16, false), "开始同步", () -> {
                if (!target.equals(g.prefs.getString(TARGET, null)) || !selected.equals(albums(g.prefs))
                        || BackupJob.releasing != null) g.toast("备份状态已变化，请重试");
                else if (allowManual(g)) enqueue(g, MERGE);
                return true;
            }, null);
            return;
        }
        enqueue(g, mode);
    }

    private static void enqueue(Gallery g, int mode) {
        g.prefs.edit().putInt(MODE, mode).remove(PAUSE).apply();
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

    // 消息只在应用内展示，不记录地址、凭据、原始异常或文件名。
    static synchronized void message(SharedPreferences prefs, String text, boolean error) {
        String time = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                .format(new java.util.Date());
        String old = prefs.getString(MESSAGES, "");
        StringBuilder result = new StringBuilder(time).append("   ").append(text);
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
        String messages = prefs.getString(MESSAGES, "暂无消息");
        prefs.edit().remove(UNREAD_ERROR).apply();
        return messages;
    }
}
