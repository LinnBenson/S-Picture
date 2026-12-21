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

    void start(String key) {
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
        if (active(album.key()) || g.album != null || g.viewer != null || g.isDestroyed()) return;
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
