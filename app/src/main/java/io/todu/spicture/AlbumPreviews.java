package io.todu.spicture;

import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;

/** 手动生成按相册排队，同一相册只保留一个任务。所有界面状态只在主线程维护。 */
final class AlbumPreviews {
    private final Gallery g;
    // 不为每轮重启另开线程池，仍在退出的系统解码器也受物理线程上限约束。
    final ThreadPoolExecutor workers = new ThreadPoolExecutor(PreviewQueue.MAX_THREADS, PreviewQueue.MAX_THREADS,
            15, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                task.run();
            }, "AlbumThumbnail"));
    private final LinkedHashMap<String, AlbumPreviewRun> tasks = new LinkedHashMap<>();
    private final Set<String> clearing = new HashSet<>();
    private AlbumPreviewRun current;
    final Set<AlbumProgress> indicators = new HashSet<>();
    // 仍按相册串行调度，第二条线程仅用于旧连接尚未退出时接手下一轮。
    private final ThreadPoolExecutor queue = new ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), work -> new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                work.run();
            }, "AlbumPreviews"));

    AlbumPreviews(Gallery g) {
        this.g = g;
        workers.allowCoreThreadTimeOut(true);
        queue.allowCoreThreadTimeOut(true);
    }

    boolean active(String key) { return tasks.containsKey(key); }

    int progress(String key) {
        var task = tasks.get(key);
        return task == null ? -2 : task.percent;
    }

    boolean owns(Server server) {
        for (var task : tasks.values()) if (task.server == server) return true;
        return false;
    }

    // 清理期间只阻止本相册重新排队，其他相册照常生成。
    void confirmClear(String key, String path) {
        String scope = g.net.cacheScope(key);
        int token = g.net.generation;
        String range = path == null ? "「" + g.title(key) + "」及其子目录的缩略图。"
                : "「" + AlbumFolders.name(path) + "」内图片和视频的缩略图（含封面），不含下级目录。";
        g.prompt("清除缩略图缓存？", g.label("仅清除" + range + "原文件和封面设置不变。",
                16, false), "清除", () -> {
            if (path != null && (token != g.net.generation || !key.equals(g.album))) return true;
            if (!scope.equals(g.net.cacheScope(key))) return true;
            // 清理单个目录时不打断整本相册的生成任务。
            if (path != null && active(key)) {
                g.toast("请先停止生成相册缩略图");
                return true;
            }
            if (!clearing.add(key)) return true;
            if (path == null) stop(key);
            Server server = g.net.server;
            g.io.execute(() -> {
                var result = clearCache(server, scope, path);
                g.runOnUiThread(() -> {
                    clearing.remove(key);
                    if (g.isDestroyed()) return;
                    if (result != null && path != null && token == g.net.generation && key.equals(g.album)
                            && g.grid.getAdapter() instanceof Tiles tiles) tiles.folderChanged(path, null);
                    if (!g.foreground()) return;
                    if (result == null) g.toast("无法读取目录，未清除缩略图");
                    else if (result.failed() > 0)
                        g.toast("已清除 " + result.deleted() + " 张，失败 " + result.failed() + " 张");
                    else if (result.deleted() == 0)
                        g.toast("没有可清除的缩略图缓存");
                    else g.toast("已清除 " + result.deleted() + " 张缩略图");
                });
            });
            return true;
        }, null);
    }

    // 列目录时不占用缓存锁，也不下载媒体。文件标识与 Media.thumbnailId 一致。
    private ThumbnailStore.ClearResult clearCache(Server server, String scope, String path) {
        Set<String> ids = Set.of();
        if (path != null && g.thumbnails.needsFolderListing(scope)) {
            if (server == null) return null;
            ids = new HashSet<>();
            try {
                for (var entry : server.list(path)) {
                    if (!entry.directory()) ids.add(scope + "." + ThumbnailStore.hash(path + entry.name()));
                }
            } catch (Exception unavailable) {
                return null;
            }
        }
        return g.thumbnails.clearThumbnails(scope, path, ids);
    }

    void start(String key) {
        if (clearing.contains(key)) {
            g.toast("正在清除缩略图缓存");
            return;
        }
        for (var album : SavedConnection.destinations(g)) {
            if (!key.equals(album.key())) continue;
            if (g.prefs.contains(AlbumPasswords.slot(key))) enqueue(album, null);
            else g.security.prompt(key, () -> promptLogin(album));
            return;
        }
        g.toast("无法读取相册配置");
    }

    private void promptLogin(SavedConnection album) {
        g.net.keys.prompt(album.key(), album.label(g), "生成缩略图", login -> enqueue(album, login));
    }

    private void enqueue(SavedConnection album, NetworkLogin login) {
        if (clearing.contains(album.key()) || active(album.key()) || g.album != null || g.viewer != null || g.isDestroyed()) return;
        if (!PreviewService.begin(g, this)) {
            g.toast("无法启动后台任务");
            return;
        }
        var task = new AlbumPreviewRun(g, album);
        task.work = new FutureTask<>(() -> {
            String message = "生成缩略图失败";
            try {
                message = task.generate(login);
            } finally {
                String result = message;
                g.runOnUiThread(() -> {
                    if (!tasks.remove(album.key(), task)) return;
                    current = null;
                    refresh();
                    if (g.foreground() && !g.isDestroyed()) g.toast(result);
                });
            }
        }, null);
        tasks.put(album.key(), task);
        refresh();
    }

    void refreshProgress(String key) {
        for (var indicator : indicators) indicator.refreshProgress(key);
    }

    private void refresh() {
        for (var indicator : indicators) indicator.refresh();
        if (tasks.isEmpty()) PreviewService.end(this);
        else if (current == null) {
            current = tasks.values().iterator().next();
            queue.execute(current.work);
        }
    }

    void stop(String key) {
        var task = tasks.remove(key);
        if (task == null) return;
        task.cancel();
        if (current == task) current = null;
        queue.remove(task.work);
        refresh();
    }

    void stopAll() {
        if (tasks.isEmpty()) return;
        for (var task : tasks.values()) task.cancel();
        current = null;
        tasks.clear();
        queue.purge();
        refresh();
    }

    void shutdown() {
        stopAll();
        queue.shutdownNow();
        workers.shutdownNow();
    }
}
