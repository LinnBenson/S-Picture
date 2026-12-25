package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import com.bumptech.glide.Glide;

import java.io.File;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** 仅清理可重新获取的图片与下载文件，不扫描媒体库或用户选择的目录。 */
final class CacheCleanup {
    private static final Predicate<String> DOWNLOAD = name -> name.startsWith("remote-");
    private static final Predicate<String> TEMP = name -> name.startsWith("dir-index-") || name.startsWith("cover-net")
            || name.startsWith("cover-thumb-") || name.startsWith("motion-")
            || name.startsWith("incoming-") || DOWNLOAD.test(name);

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

    private static final String LAST_SWEEP = "lastCacheSweep";
    static final long PERIOD = TimeUnit.HOURS.toMillis(4);
    private static final long RETRY = TimeUnit.MINUTES.toMillis(30);
    private static final java.util.concurrent.atomic.AtomicBoolean sweeping =
            new java.util.concurrent.atomic.AtomicBoolean();

    // 只在前台检查。跨界面重建和进程重启复用上次完成时间，系统时间回拨时重新计时。
    static long sweep(Gallery g, Network network) {
        if (!sweeping.compareAndSet(false, true)) return RETRY;
        try {
            long elapsed = System.currentTimeMillis() - g.prefs.getLong(LAST_SWEEP, 0);
            if (elapsed >= 0 && elapsed < PERIOD) {
                long free = g.getCacheDir().getUsableSpace();
                if (free <= 0 || free >= (512L << 20)) return PERIOD - elapsed;
                if (elapsed < RETRY) return RETRY - elapsed;
            }
            long ticket = revision;
            if (!current(ticket)) return RETRY;
            prune(g, network);
            if (!current(ticket)) return RETRY;
            g.prefs.edit().putLong(LAST_SWEEP, System.currentTimeMillis()).apply();
            return PERIOD;
        } finally {
            sweeping.set(false);
        }
    }

    // 分享接收方可能在应用重启后才打开文件，保留一天。有效的封面由相册配置管理。
    private static void prune(Gallery g, Network network) {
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
        WorkDirectories.prune(g, cutoff, true);
        DownloadCache.prune(g, cutoff);
        var files = g.getCacheDir().listFiles();
        if (files == null) return;
        long now = System.currentTimeMillis();
        for (var file : files) {
            if (!current(ticket)) return;
            String name = file.getName();
            if (!TEMP.test(name) || !file.isFile() || covers.contains(file)) continue;
            if (name.endsWith(".part")) {
                CacheParts.remove(file, false);
            } else if (name.startsWith("dir-index-")) {
                synchronized (CacheCleanup.class) {
                    if (DirectoryIndex.expired(file, now)) file.delete();
                }
            } else if (file.lastModified() < cutoff
                    || name.endsWith(".media") && !name.endsWith(".sealed.media")) {
                file.delete();
            }
        }
    }

    private static void migrateCover(Gallery g, long ticket, File target) {
        File old = new File(target.getParentFile(), target.getName().replace(".sealed.media", ".media"));
        if (!old.isFile()) return;
        File temp = null;
        try {
            if (target.isFile()) return;
            temp = CacheParts.create("cover-net-", "", g.getCacheDir());
            try (var in = new java.io.FileInputStream(old); var out = CacheCipher.output(temp, target)) {
                CacheCipher.copy(in, out);
            }
            if (!target.exists()) publish(ticket, temp, target);
        } catch (java.io.IOException ignored) {
            // 原件仍在服务器，迁移失败后打开相册时按原选择恢复。
        } finally {
            CacheParts.finish(temp);
            old.delete();
        }
    }

    enum Kind {
        THUMB(R.string.ui_cache_thumbnails), INDEX(R.string.ui_folder_index), PREVIEW(R.string.ui_previews), COVER(R.string.ui_album_covers),
        DOWNLOADS(R.string.ui_temporary_downloads), INCOMING(R.string.ui_incoming_shares), MOTION(R.string.ui_motion_photo_files), OTHER(R.string.ui_other_image_cache);

        final int label;

        Kind(int label) {
            this.label = label;
        }
    }

    // 总数和弹窗共用同一次磁盘扫描，避免文件增删时两处数字不一致。
    static long[] measure(Gallery g) {
        long[] sizes = new long[Kind.values().length];
        g.thumbnails.measure((preview, bytes) ->
                sizes[(preview ? Kind.PREVIEW : Kind.THUMB).ordinal()] += bytes);
        var files = g.getCacheDir().listFiles();
        if (files != null) for (var file : files) {
            String name = file.getName();
            if ((!TEMP.test(name) && !RandomFolderCover.cacheFile(name)) || !file.isFile()) continue;
            Kind kind;
            if (name.startsWith("dir-index-")) kind = Kind.INDEX;
            else if (name.startsWith("motion-")) kind = Kind.MOTION;
            else if (name.startsWith("incoming-")) kind = Kind.INCOMING;
            else if (DOWNLOAD.test(name)) kind = Kind.DOWNLOADS;
            else kind = Kind.COVER;
            sizes[kind.ordinal()] += file.length();
        }
        sizes[Kind.COVER.ordinal()] += size(g.getFilesDir(), RandomFolderCover::cacheFile);
        sizes[Kind.DOWNLOADS.ordinal()] += size(RemoteDownloads.directory(g), DOWNLOAD);
        File glide = new File(g.getCacheDir(),
                com.bumptech.glide.load.engine.cache.DiskCache.Factory.DEFAULT_DISK_CACHE_DIR);
        sizes[Kind.OTHER.ordinal()] = size(glide, name -> !name.startsWith("journal"));
        return sizes;
    }

    private static long size(File directory, Predicate<String> matches) {
        long total = 0;
        File[] files = directory.listFiles();
        if (files != null) {
            for (var file : files)
                if (matches.test(file.getName()) && file.isFile()) total += file.length();
        }
        return total;
    }

    static String format(long bytes) {
        return bytes == 0 ? "0 B" : android.text.format.Formatter.formatShortFileSize(AppLanguage.context(), bytes);
    }

    static void confirm(Gallery g, long[] sizes, Runnable refresh) {
        var list = g.box(true);
        for (var kind : Kind.values()) {
            long bytes = sizes[kind.ordinal()];
            if (bytes == 0 && (kind == Kind.MOTION || kind == Kind.OTHER || kind == Kind.INCOMING)) continue;
            var row = g.box(false);
            g.pad(row, 0, 6);
            row.addView(g.label(tr(kind.label), 16, false),
                    new android.widget.LinearLayout.LayoutParams(0, -2, 1));
            var value = g.label(format(bytes), 15, false);
            value.setTextColor(Screen.MUTED);
            row.addView(value, -2, -2);
            list.addView(row, -1, -2);
        }
        g.prompt(tr(R.string.ui_clear_cache), list, tr(R.string.ui_clear_all), () -> {
            g.prompt(tr(R.string.ui_clear_cache), g.label(tr(R.string.ui_clear_all_cached_data_for_this), 16, false),
                    tr(R.string.ui_confirm), () -> clear(g, refresh, false), null);
            return true;
        }, null, tr(R.string.ui_clear_downloads), () -> clear(g, refresh, true), true);
    }

    private static boolean clear(Gallery g, Runnable refresh, boolean downloadsOnly) {
        // 单独清理下载时保留其他缓存的写入任务及其版本号。
        if (!downloadsOnly) {
            if (!begin()) return true;
            g.generating.stopAll();
            g.recent.clear();
            g.coverRatios.clear();
            Glide.get(g).clearMemory();
        }
        new Thread(() -> {
            String result = clearFiles(g, downloadsOnly);
            g.runOnUiThread(() -> {
                if (g.isDestroyed()) return;
                refresh.run();
                g.toast(result);
            });
        }, "CacheCleanup").start();
        return true;
    }

    private static String clearFiles(Gallery g, boolean downloadsOnly) {
        try {
            boolean ok = true;
            if (!downloadsOnly) {
                WorkDirectories.prune(g, System.currentTimeMillis() - GRACE, true);
                ok = FolderPreview.clear(g, null);
                ok &= remove(g.getCacheDir(), RandomFolderCover::cacheFile);
                ok &= remove(g.getFilesDir(), RandomFolderCover::cacheFile);
                ok &= g.thumbnails.clearCache();
            }
            var downloads = DownloadCache.clear(g);
            // 缓存根目录也可能有临时下载，与弹窗的统计范围保持一致。
            ok &= remove(g.getCacheDir(), downloadsOnly ? DOWNLOAD : TEMP);
            if (!downloadsOnly) Glide.get(g).clearDiskCache();
            if (!ok || !downloads.success()) return tr(R.string.ui_some_cache_files_remain);
            if (downloads.retained()) return tr(R.string.ui_cache_cleared_files_in_use_were);
            return downloadsOnly ? tr(R.string.ui_temporary_downloads_cleared) : tr(R.string.ui_cache_cleared);
        } catch (RuntimeException failure) {
            return tr(R.string.ui_some_cache_files_remain);
        } finally {
            if (!downloadsOnly) finish();
        }
    }

    static boolean remove(File directory, Predicate<String> matches) {
        File[] files = directory.listFiles();
        if (files == null) return !directory.exists();
        boolean ok = true;
        for (File file : files) {
            if (!file.isFile() || !matches.test(file.getName())) continue;
            if (file.getName().endsWith(".part")) ok &= CacheParts.remove(file, true);
            else if (!file.delete() && file.exists()) ok = false;
        }
        return ok;
    }
}
