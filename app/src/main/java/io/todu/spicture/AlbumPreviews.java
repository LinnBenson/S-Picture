package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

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
        String range = path == null ? tr(R.string.ui_clear_thumbnails_in) + g.title(key) + tr(R.string.ui_and_its_subfolders)
                : tr(R.string.ui_clear_thumbnails_only_in) + AlbumFolders.name(path) + tr(R.string.ui_excluding_subfolders);
        String coverKey = path == null ? null : FolderPreview.slot(scope, path);
        String coverId = coverKey == null ? null : g.prefs.getString(coverKey, null);
        int note = path != null && RandomFolderCover.file(g, coverId) == null
                ? R.string.ui_clear_thumbnails_note : R.string.ui_clear_random_cover_note;
        g.dangerPrompt(tr(R.string.ui_clear_cached_thumbnails), g.label(range + tr(note),
                16, false), tr(R.string.ui_clear), () -> {
            if (path != null && (token != g.net.generation || !key.equals(g.album))) return true;
            if (!scope.equals(g.net.cacheScope(key))) return true;
            // 清理单个目录时不打断整本相册的生成任务。
            if (path != null && active(key)) {
                g.toast(tr(R.string.ui_stop_generating_thumbnails_first));
                return true;
            }
            if (!clearing.add(key)) return true;
            if (path == null) stop(key);
            Server server = g.net.server;
            g.io.execute(() -> {
                var thumbnails = clearCache(server, scope, path);
                g.runOnUiThread(() -> {
                    var result = FolderPreview.clearRandom(g, coverKey, coverId, thumbnails);
                    clearing.remove(key);
                    if (g.isDestroyed()) return;
                    if (result != null && path != null && token == g.net.generation && key.equals(g.album)
                            && g.grid.getAdapter() instanceof Tiles tiles) tiles.folderChanged(path, null);
                    if (!g.foreground()) return;
                    if (result == null) g.toast(tr(R.string.ui_cannot_read_folder_no_thumbnails_cleared));
                    else if (result.failed() > 0)
                        g.toast(tr(R.string.ui_cleared) + result.deleted() + tr(R.string.ui_failed_photos) + result.failed() + tr(R.string.ui_photo_unit));
                    else if (result.deleted() == 0)
                        g.toast(tr(R.string.ui_no_cached_thumbnails));
                    else g.toast(tr(R.string.ui_cleared) + result.deleted() + tr(R.string.ui_thumbnails));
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
        var result = g.thumbnails.clearThumbnails(scope, path, ids);
        return path == null ? FolderPreview.clearRandoms(g, scope, result) : result;
    }

    void start(String key) {
        if (clearing.contains(key)) {
            g.toast(tr(R.string.ui_clearing_thumbnails));
            return;
        }
        for (var album : SavedConnection.destinations(g)) {
            if (!key.equals(album.key())) continue;
            if (g.prefs.contains(AlbumPasswords.slot(key))) enqueue(album, null);
            else g.security.prompt(key, () -> promptLogin(album));
            return;
        }
        g.toast(tr(R.string.ui_could_not_read_album_settings));
    }

    private void promptLogin(SavedConnection album) {
        g.net.keys.prompt(album.key(), album.label(g), tr(R.string.ui_generate_thumbnails), login -> enqueue(album, login));
    }

    private void enqueue(SavedConnection album, NetworkLogin login) {
        if (clearing.contains(album.key()) || active(album.key()) || g.album != null || g.viewer != null || g.isDestroyed()) return;
        if (!PreviewService.begin(g, this)) {
            g.toast(tr(R.string.ui_could_not_start_background_task));
            return;
        }
        if (!PreviewCheckpoint.pending(g, album.key())) PreviewCheckpoint.mark(g, album.key());
        tasks.put(album.key(), create(album, login));
        refresh();
    }

    private AlbumPreviewRun create(SavedConnection album, NetworkLogin login) {
        var task = new AlbumPreviewRun(g, album, login);
        task.work = new FutureTask<>(() -> {
            String message = tr(R.string.ui_could_not_generate_thumbnails);
            try {
                message = task.generate();
            } finally {
                String result = message;
                g.runOnUiThread(() -> {
                    if (!tasks.remove(album.key(), task)) return;
                    if (task.complete) PreviewCheckpoint.clear(g, album.key());
                    current = null;
                    refresh();
                    if (g.foreground() && !g.isDestroyed()) g.toast(result);
                });
            }
        }, null);
        return task;
    }

    private boolean held;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable resume = () -> {
        held = false;
        refresh();
    };

    // 只撤销当前连接，保留队列顺序。恢复时从最近的目录检查点补缺。
    void browsing(boolean active) {
        main.removeCallbacks(resume);
        if (!active) {
            if (held && !tasks.isEmpty()) main.postDelayed(resume, 1500);
            else held = false;
            return;
        }
        held = true;
        if (current == null) return;
        var interrupted = current;
        current = null;
        interrupted.cancel();
        queue.remove(interrupted.work);
        tasks.put(interrupted.album.key(), create(interrupted.album, interrupted.login));
        refresh();
    }

    void refreshProgress(String key) {
        for (var indicator : indicators) indicator.refreshProgress(key);
    }

    private void refresh() {
        for (var indicator : indicators) indicator.refresh();
        if (tasks.isEmpty()) {
            main.removeCallbacks(resume);
            held = false;
            PreviewService.end(this);
        } else if (!held && current == null) {
            current = tasks.values().iterator().next();
            queue.execute(current.work);
        }
    }

    private boolean restored;

    // 每次创建窗口只恢复一次。首屏不等磁盘读取，回到主线程后再核对配置和权限。
    void restore() {
        if (restored || g.isDestroyed() || !g.foreground()) return;
        restored = true;
        g.io.execute(() -> {
            if (!PreviewCheckpoint.hasTasks(g)) return;
            var saved = SavedConnection.destinations(g);
            g.runOnUiThread(() -> {
                if (g.isDestroyed()) return;
                if (!g.foreground()) {
                    restored = false;
                    return;
                }
                for (var album : saved) {
                    String key = album.key();
                    if (PreviewCheckpoint.pending(g, key) && !g.security.locked(key)
                            && album.data().equals(g.prefs.getString(key, null))
                            && g.prefs.contains(AlbumPasswords.slot(key))) enqueue(album, null);
                }
            });
        });
    }

    void stop(String key) {
        PreviewCheckpoint.clear(g, key);
        var task = tasks.remove(key);
        if (task == null) return;
        task.cancel();
        if (current == task) current = null;
        queue.remove(task.work);
        refresh();
    }

    void stopAll() {
        for (var album : SavedConnection.destinations(g)) PreviewCheckpoint.clear(g, album.key());
        cancelQueue();
    }

    private void cancelQueue() {
        if (tasks.isEmpty()) return;
        for (var task : tasks.values()) task.cancel();
        current = null;
        tasks.clear();
        queue.purge();
        refresh();
    }

    void shutdown() {
        cancelQueue();
        queue.shutdownNow();
        workers.shutdownNow();
    }
}
