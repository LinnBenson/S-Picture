package io.todu.spicture;

import android.content.SharedPreferences;
import java.io.File;
import java.util.*;

/** 下载文件名仅包含来源和路径的摘要。分享授权可能跨进程重启，播放只在当前进程持有。 */
final class DownloadCache {
    private static final String PREFIX = "remote-";
    private static final Set<File> playing = new HashSet<>();
    private static final Set<File> deferred = new HashSet<>();

    private static SharedPreferences shares(Gallery g) {
        return g.getSharedPreferences("shared_downloads", 0);
    }

    static void shared(Gallery g, List<Media> items) {
        long until = System.currentTimeMillis() + CacheCleanup.GRACE;
        var edit = shares(g).edit();
        for (var item : items) {
            var file = RemoteActions.localFile(g, item);
            if (file != null) edit.putLong(file.getName(), until);
        }
        edit.apply();
    }

    static synchronized void hold(File file) {
        if (file != null) playing.add(file);
    }

    static synchronized void release(Gallery g, File file) {
        if (file == null) return;
        playing.remove(file);
        if (deferred.remove(file)) g.io.execute(() -> discard(g, file));
    }

    private static synchronized boolean inUse(File file) {
        if (playing.contains(file)) {
            deferred.add(file);
            return true;
        }
        return false;
    }

    static boolean discard(Gallery g, File file) {
        if (inUse(file) || shares(g).getLong(file.getName(), 0) > System.currentTimeMillis()) return false;
        return file.delete() || !file.exists();
    }

    static boolean clear(Gallery g) {
        File[] files = RemoteDownloads.directory(g).listFiles();
        if (files == null) return !RemoteDownloads.directory(g).exists();
        boolean complete = true;
        for (var file : files)
            if (file.getName().startsWith(PREFIX)) complete &= discard(g, file);
        return complete;
    }

    // 一批删除只枚举一次目录。同一路径的不同下载副本一起清理。
    static void remove(Gallery g, String scope, Set<String> ids) {
        File[] files = RemoteDownloads.directory(g).listFiles();
        if (files == null) return;
        String prefix = PREFIX + scope + ".";
        for (var file : files) {
            String name = file.getName();
            if (!name.startsWith(prefix)) continue;
            int end = name.indexOf('.', prefix.length());
            if (end > 0 && (ids == null || ids.contains(name.substring(PREFIX.length(), end)))) discard(g, file);
        }
    }

    static void prune(Gallery g, long cutoff) {
        var prefs = shares(g);
        var edit = prefs.edit();
        long now = System.currentTimeMillis();
        for (var name : prefs.getAll().keySet())
            if (prefs.getLong(name, 0) <= now) edit.remove(name);
        edit.apply();
        File[] files = RemoteDownloads.directory(g).listFiles();
        if (files == null) return;
        for (var file : files)
            if (file.getName().startsWith(PREFIX) && file.lastModified() < cutoff) discard(g, file);
    }
}
