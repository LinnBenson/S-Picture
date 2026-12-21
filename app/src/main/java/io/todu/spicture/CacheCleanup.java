package io.todu.spicture;

import com.bumptech.glide.Glide;

import java.io.File;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** 仅清理可重新获取的图片与下载文件，不扫描媒体库或用户选择的目录。 */
final class CacheCleanup {
    private static final Predicate<String> DOWNLOAD = name -> name.startsWith("remote-");
    private static final Predicate<String> TEMP = name -> name.startsWith("dir-index-") || name.startsWith("cover-net")
            || name.startsWith("cover-thumb-") || name.startsWith("motion-") || DOWNLOAD.test(name);

    private static volatile long revision;
    private static volatile boolean clearing;
    static final long GRACE = TimeUnit.HOURS.toMillis(24);

    static boolean current(long ticket) {
        return !clearing && ticket == revision;
    }

    static long revision() {
        return revision;
    }

    // 与手动清理串行完成最后一次改名，旧任务不能把封面重新写回来。
    static synchronized boolean publish(long ticket, File temp, File target) {
        return !clearing && ticket == revision && temp.length() > 0 && temp.renameTo(target);
    }

    private static synchronized boolean begin() {
        if (clearing) return false;
        clearing = true;
        revision++;
        return true;
    }

    private static synchronized void finish() {
        revision++;
        clearing = false;
    }

    // 分享接收方可能在应用重启后才打开文件，保留一天。有效的封面由相册配置管理。
    static void prune(Gallery g, Network network) {
        long ticket = revision;
        if (!current(ticket)) return;
        g.thumbnails.expire();
        if (!g.prefs.getBoolean("sealedCache", false)) {
            // 旧版手选封面曾由 Glide 另存明文副本。
            Glide.get(g).clearDiskCache();
            g.prefs.edit().putBoolean("sealedCache", true).apply();
        }
        long cutoff = System.currentTimeMillis() - GRACE;
        var covers = new HashSet<File>();
        for (String key : g.prefs.getAll().keySet()) {
            if (!key.startsWith("net:")) continue;
            String scope = network.cacheScope(key);
            String chosen = g.prefs.getString(AlbumCovers.slot(key), null);
            covers.add(chosen == null ? NetworkCover.file(g, scope) : AlbumCovers.chosen(g, scope, chosen));
        }
        for (File target : covers) {
            if (!current(ticket)) return;
            migrateCover(g, ticket, target);
        }
        DownloadCache.prune(g, cutoff);
        var files = g.getCacheDir().listFiles();
        if (files == null) return;
        long total = size(RemoteDownloads.directory(g), DOWNLOAD);
        var unused = new java.util.ArrayList<File>();
        for (var file : files) {
            String name = file.getName();
            if (!TEMP.test(name) || !file.isFile()) continue;
            if (!covers.contains(file) && (file.lastModified() < cutoff
                    || name.endsWith(".media") && !name.endsWith(".sealed.media"))) {
                file.delete();
                continue;
            }
            total += file.length();
            if (!covers.contains(file) && (name.endsWith(".sealed.media") || name.startsWith("dir-index-"))) unused.add(file);
        }
        // 原图封面和正在分享的下载不参与提前淘汰，空间紧张时先回收孤立封面。
        long limit = Math.min(256L << 20, g.getCacheDir().getUsableSpace() / 20);
        if (total <= limit) return;
        unused.sort(java.util.Comparator.comparingLong(File::lastModified));
        for (var file : unused) {
            if (total <= limit || !current(ticket)) break;
            long length = file.length();
            if (file.delete()) total -= length;
        }
    }

    private static void migrateCover(Gallery g, long ticket, File target) {
        File old = new File(target.getParentFile(), target.getName().replace(".sealed.media", ".media"));
        if (!old.isFile()) return;
        File temp = null;
        try {
            if (target.isFile()) return;
            temp = File.createTempFile("cover-net-", ".part", g.getCacheDir());
            try (var in = new java.io.FileInputStream(old); var out = CacheCipher.output(temp, target)) {
                CacheCipher.copy(in, out);
            }
            if (!target.exists()) publish(ticket, temp, target);
        } catch (java.io.IOException ignored) {
            // 原件仍在服务器，迁移失败后打开相册时按原选择恢复。
        } finally {
            if (temp != null) temp.delete();
            old.delete();
        }
    }

    // 与清理范围共用文件筛选规则，统计只在工作线程运行。
    static long size(Gallery g) {
        File glide = new File(g.getCacheDir(),
                com.bumptech.glide.load.engine.cache.DiskCache.Factory.DEFAULT_DISK_CACHE_DIR);
        return g.thumbnails.cacheSize()
                + size(RemoteDownloads.directory(g), DOWNLOAD)
                + size(g.getCacheDir(), TEMP)
                + size(glide, name -> !name.startsWith("journal"));
    }

    static long size(File directory, Predicate<String> matches) {
        long total = 0;
        File[] files = directory.listFiles();
        if (files != null) {
            for (var file : files)
                if (matches.test(file.getName()) && file.isFile()) total += file.length();
        }
        return total;
    }

    static void confirm(Gallery g, Runnable refresh) {
        g.prompt("清除缓存？", g.label("将清除目录索引、缩略图、预览图、封面缓存和临时下载。\n原文件和封面设置不变。正在播放或分享的文件暂不清除。", 16, false),
                "清除", () -> {
                    if (!begin()) return true;
                    g.generating.stopAll();
                    g.recent.clear();
                    g.coverRatios.clear();
                    Glide glide = Glide.get(g);
                    glide.clearMemory();
                    new Thread(() -> {
                        boolean ok;
                        try {
                            FolderPreview.clear(g, null);
                            ok = g.thumbnails.clearCache();
                            ok &= DownloadCache.clear(g);
                            ok &= remove(g.getCacheDir(), TEMP);
                            glide.clearDiskCache();
                            ok &= size(g) == 0;
                        } catch (RuntimeException failure) {
                            ok = false;
                        } finally {
                            finish();
                        }
                        String result = ok ? "缓存已清除" : "部分缓存未清除";
                        g.runOnUiThread(() -> {
                            if (g.isDestroyed()) return;
                            refresh.run();
                            g.toast(result);
                        });
                    }, "CacheCleanup").start();
                    return true;
                }, null);
    }

    static boolean remove(File directory, Predicate<String> matches) {
        File[] files = directory.listFiles();
        if (files == null) return !directory.exists();
        boolean ok = true;
        for (File file : files) {
            if (file.isFile() && matches.test(file.getName()) && !file.delete() && file.exists())
                ok = false;
        }
        return ok;
    }
}
