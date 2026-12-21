package io.todu.spicture;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;

/** 手动生成按相册排队，同一相册只保留一个任务。所有界面状态只在主线程维护。 */
final class AlbumPreviews {
    private final Gallery g;
    private final HashMap<String, AlbumPreviewRun> tasks = new HashMap<>();
    final Set<AlbumProgress> indicators = new HashSet<>();
    private final ThreadPoolExecutor queue = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), work -> new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                work.run();
            }, "AlbumPreviews"));

    AlbumPreviews(Gallery g) { this.g = g; }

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
        tasks.put(album.key(), task);
        refresh();
        task.work = queue.submit(() -> {
            String message = task.generate(login);
            g.runOnUiThread(() -> {
                if (!tasks.remove(album.key(), task)) return;
                refresh();
                if (g.foreground() && !g.isDestroyed()) g.toast(message);
            });
        });
    }

    void refreshProgress(String key) {
        for (var indicator : indicators) indicator.refreshProgress(key);
    }

    private void refresh() {
        for (var indicator : indicators) indicator.refresh();
        if (tasks.isEmpty()) PreviewService.end(this);
    }

    void stop(String key) {
        var task = tasks.remove(key);
        if (task == null) return;
        task.cancel();
        refresh();
    }

    void stopAll() {
        if (tasks.isEmpty()) return;
        for (var task : tasks.values()) task.cancel();
        tasks.clear();
        queue.purge();
        refresh();
    }

    void shutdown() {
        stopAll();
        queue.shutdownNow();
    }
}
