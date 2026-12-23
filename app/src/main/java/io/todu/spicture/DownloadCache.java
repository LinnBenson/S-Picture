package io.todu.spicture;

import android.content.SharedPreferences;
import android.net.Uri;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.*;

/** 仅管理网络原件副本。当前页、分享准备和下载交接可同时持有同一份文件。 */
final class DownloadCache {
    private static final String PREFIX = "remote-";
    private static final Map<File, Integer> held = new HashMap<>();
    private static final Set<File> deferred = new HashSet<>();
    private static final Map<File, WeakReference<Media>> owners = new HashMap<>();
    // 只保留近期原件的版本索引，实际文件仍受容量、过期和手动清理约束。
    private static final LinkedHashMap<String, File> recent = new LinkedHashMap<>();
    private static final Object sweepLock = new Object();
    private static final long MAX_BYTES = 1L << 30;
    // 只统计已发布的原件。扫描期间有增删时保留增量，避免旧快照覆盖新值。
    private static long estimated = -1, changes;

    static synchronized boolean publish(long ticket, File temp, File target) {
        if (!CacheCleanup.publish(ticket, temp, target)) return false;
        changes++;
        if (estimated >= 0) estimated += target.length();
        return true;
    }

    private record Candidate(File file, long size, long used) {}
    record Result(boolean success, boolean retained) {}

    private static SharedPreferences shares(Gallery g) {
        return g.getSharedPreferences("shared_downloads", 0);
    }

    static synchronized void shared(Gallery g, List<Media> items) {
        long until = System.currentTimeMillis() + CacheCleanup.GRACE;
        var edit = shares(g).edit();
        for (var item : items) {
            var file = RemoteActions.localFile(g, item);
            if (file != null) edit.putLong(file.getName(), until);
        }
        edit.apply();
    }

    static synchronized void attach(Media item, File file) {
        recent.remove(item.contentKey());
        owners.put(file, new WeakReference<>(item));
        item.uri = Uri.fromFile(file);
    }

    static synchronized boolean park(Media item, File file) {
        if (item.removed || item.video() || item.size <= 0 || deferred.contains(file)
                || (item.time <= 0 && !WebDav.strong(item.remoteTag))) return false;
        item.uri = null;
        owners.remove(file);
        recent.put(item.contentKey(), file);
        if (recent.size() > 128) recent.remove(recent.keySet().iterator().next());
        return true;
    }

    // 调用方在后台复查服务器版本，持有期间不能被限额清理回收。
    static synchronized File recent(Media item) {
        File file = recent.get(item.contentKey());
        if (file == null || deferred.contains(file)) return null;
        if (!file.isFile() || file.length() != item.size) {
            recent.remove(item.contentKey());
            return null;
        }
        hold(file);
        return file;
    }

    private static void invalidate(File file) {
        recent.values().remove(file);
        var ref = owners.remove(file);
        Media item = ref == null ? null : ref.get();
        if (item != null && Uri.fromFile(file).equals(item.uri)) item.uri = null;
    }

    static synchronized void hold(File file) {
        if (file != null) held.merge(file, 1, Integer::sum);
    }

    // 系统也可能自行回收缓存。使用前检查，失效后让原有下载或流播放流程接管。
    static synchronized File acquire(Gallery g, Media item) {
        File file = RemoteActions.localFile(g, item);
        if (file == null) return null;
        if (!file.isFile() || (item.size > 0 && file.length() != item.size)) {
            invalidate(file);
            if (Uri.fromFile(file).equals(item.uri)) item.uri = null;
            return null;
        }
        hold(file);
        return file;
    }

    static void release(Gallery g, File file) {
        if (file == null) return;
        boolean remove;
        synchronized (DownloadCache.class) {
            Integer count = held.get(file);
            if (count == null) return;
            if (count > 1) {
                held.put(file, count - 1);
                return;
            }
            held.remove(file);
            remove = deferred.remove(file);
        }
        if (!g.io.isShutdown()) {
            g.io.execute(() -> {
                if (remove) discard(g, file);
                else file.setLastModified(System.currentTimeMillis());
            });
            g.scheduleDownloadTrim();
        }
    }

    private static boolean protectedFile(Gallery g, File file) {
        return held.containsKey(file) || shares(g).getLong(file.getName(), 0) > System.currentTimeMillis();
    }

    static synchronized boolean discard(Gallery g, File file) {
        if (held.containsKey(file)) {
            deferred.add(file);
            return false;
        }
        if (protectedFile(g, file)) return false;
        long size = estimated >= 0 ? file.length() : 0;
        if (!file.delete() && file.exists()) return false;
        changes++;
        if (estimated >= 0) estimated = Math.max(0, estimated - size);
        invalidate(file);
        return true;
    }

    static Result clear(Gallery g) {
        File[] files = RemoteDownloads.directory(g).listFiles();
        if (files == null) return new Result(!RemoteDownloads.directory(g).exists(), false);
        boolean success = true, retained = false;
        for (var file : files) {
            if (!file.getName().startsWith(PREFIX) || !file.isFile()) continue;
            if (file.getName().endsWith(".part")) {
                success &= CacheParts.remove(file, true);
                retained |= file.exists();
                continue;
            }
            synchronized (DownloadCache.class) {
                if (protectedFile(g, file)) {
                    retained = true;
                    if (held.containsKey(file)) deferred.add(file);
                } else success &= discard(g, file);
            }
        }
        return new Result(success, retained);
    }

    // 一批删除只枚举一次目录。同一路径的不同下载副本一起清理。
    static void remove(Gallery g, String scope, Set<String> ids) {
        File[] files = RemoteDownloads.directory(g).listFiles();
        if (files == null) return;
        String prefix = PREFIX + scope + ".";
        for (var file : files) {
            String name = file.getName();
            if (!name.startsWith(prefix) || name.endsWith(".part")) continue;
            int end = name.indexOf('.', prefix.length());
            if (end > 0 && (ids == null || ids.contains(name.substring(PREFIX.length(), end)))) discard(g, file);
        }
    }

    static void prune(Gallery g, long cutoff) {
        synchronized (DownloadCache.class) {
            var prefs = shares(g);
            var edit = prefs.edit();
            long now = System.currentTimeMillis();
            for (var name : prefs.getAll().keySet())
                if (prefs.getLong(name, 0) <= now) edit.remove(name);
            edit.apply();
            owners.entrySet().removeIf(e -> e.getValue().get() == null);
        }
        trim(g, cutoff);
    }

    // 保护中的文件计入总量，超额时只淘汰空闲副本，不打断播放和分享。
    static void trim(Gallery g, long cutoff) {
        // 定时清理和下载后的限额检查串行执行，避免按过时的总量重复淘汰。
        synchronized (sweepLock) {
            trimFiles(g, cutoff);
        }
    }

    private static void trimFiles(Gallery g, long cutoff) {
        File dir = RemoteDownloads.directory(g);
        long available = dir.getUsableSpace();
        long limit = available > 0 ? Math.min(MAX_BYTES, available / 20) : MAX_BYTES;
        long version;
        synchronized (DownloadCache.class) {
            // 翻页后只检查剩余空间和计数，首次、超限及定时清理才枚举目录。
            if (cutoff == 0 && estimated >= 0 && estimated <= limit) return;
            version = changes;
        }
        File[] files = dir.listFiles();
        if (files == null) return;
        long total = 0;
        var candidates = new ArrayList<Candidate>();
        for (File file : files) {
            if (!file.getName().startsWith(PREFIX) || !file.isFile()) continue;
            if (file.getName().endsWith(".part")) {
                if (cutoff > 0) CacheParts.remove(file, false);
                continue;
            }
            long size = file.length();
            total += size;
            candidates.add(new Candidate(file, size, file.lastModified()));
        }
        synchronized (DownloadCache.class) {
            if (version == changes) estimated = total;
        }
        if (total <= limit && cutoff == 0) return;
        candidates.sort(Comparator.comparingLong(Candidate::used));
        for (var candidate : candidates) {
            if (total <= limit && candidate.used >= cutoff) break;
            synchronized (DownloadCache.class) {
                File file = candidate.file;
                if (!protectedFile(g, file) && file.lastModified() == candidate.used && discard(g, file))
                    total -= candidate.size;
            }
        }
    }
}
