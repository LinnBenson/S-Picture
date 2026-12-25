package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.concurrent.*;

/** 后台连接与浏览连接独立。手动生成覆盖整个相册，只补当前文件版本缺失的缩略图。 */
final class AlbumPreviewRun {
    private final Gallery g;
    final SavedConnection album;
    final NetworkLogin login;
    private final String scope;
    private final int width;
    private final long ticket = CacheCleanup.revision();
    final Server server;
    FutureTask<Void> work;
    volatile int percent = -1;
    private volatile boolean cancelled, connecting;
    private long nextCheckpoint;
    volatile boolean complete;

    AlbumPreviewRun(Gallery g, SavedConnection album, NetworkLogin login) {
        this.login = login;
        this.g = g;
        this.album = album;
        scope = g.net.cacheScope(album.key());
        server = new Server(album.endpoints(), album.literal(), album.key());
        width = g.grid != null && g.grid.getAdapter() instanceof Tiles tiles
                ? Math.max(1, (g.grid.getWidth() - g.grid.getPaddingLeft() - g.grid.getPaddingRight())
                        / tiles.columns - g.dp(6)) : 512;
    }

    void cancel() {
        cancelled = true;
        work.cancel(true);
        // 手动任务独占连接。包含 SMB 目录枚举在内的阻塞请求由专用关闭队列中止。
        if (connecting) server.abortBackground();
    }

    private boolean stopped() {
        return cancelled || Thread.currentThread().isInterrupted() || !CacheCleanup.current(ticket);
    }

    String generate() {
        try (server) {
            NetworkLogin secret = login == null ? album.login(g) : login;
            if (secret == null) return tr(R.string.ui_sign_in_to_the_network_album);
            connecting = true;
            if (stopped()) return tr(R.string.ui_thumbnail_generation_stopped);
            String root = new org.json.JSONArray(album.data()).getString(3);
            var first = server.openAlbum(g, album.ssh(), album.user(), secret, root);
            if (stopped()) return tr(R.string.ui_thumbnail_generation_stopped);
            g.thumbnails.open();
            var state = new PreviewCheckpoint(g, album.key(), scope, ticket);
            state.load(root);
            process(root, first, state);
            if (stopped()) return tr(R.string.ui_thumbnail_generation_stopped);
            complete = true;
            if (state.generated + state.failed + state.skipped == 0) return tr(R.string.ui_no_thumbnails_needed);
            String message = tr(R.string.ui_generated) + state.generated + tr(R.string.ui_thumbnails);
            if (state.failed > 0) message += "，" + state.failed + tr(R.string.ui_failed);
            if (state.skipped > 0) message += "，" + state.skipped + tr(R.string.ui_folders_unread);
            return message;
        } catch (Exception failure) {
            return stopped() ? tr(R.string.ui_thumbnail_generation_stopped) : tr(R.string.ui_check_the_connection_and_folder_permissions);
        }
    }

    // 分组扫描和生成，首批可立即显示。只有整组结束才推进目录检查点。
    private void process(String root, List<Server.Entry> first, PreviewCheckpoint state) throws Exception {
        var scan = new DirectoryScan(album.key(), scope, album.data(), server, 0, root, ScanRange.ALL);
        var covers = new FolderCoverBatch(g, album.key(), scope, root, state.samples, ticket, this::stopped);
        var restored = new HashSet<>(state.paths);
        while (!stopped() && !state.paths.isEmpty()) {
            var group = new ArrayList<String>();
            var pages = new java.util.LinkedHashMap<String, DirectoryScan.Page>();
            var missing = new ArrayList<Media>();
            var seen = new HashSet<String>();
            var iterator = state.paths.iterator();
            var children = new ArrayList<String>();
            while (iterator.hasNext() && group.size() < 32 && missing.size() < 128 && !stopped()) {
                String path = iterator.next();
                group.add(path);
                try {
                    // 中断期间目录可能被替换为链接，恢复时重新检查路径。
                    if (!root.equals(path) && restored.remove(path)) server.checkDirectory(path, root);
                    var page = scan.parse(path, root.equals(path) ? first : list(path));
                    if (covers.includes(page)) pages.put(path, page);
                    for (var child : page.children()) children.add(child.path());
                    for (var item : page.media()) {
                        if (stopped()) return;
                        if (seen.add(item.remote) && !g.thumbnails.hasPreview(item)) missing.add(item);
                    }
                } catch (Exception failure) {
                    if (stopped() || root.equals(path)) throw failure;
                    state.skipped++;
                }
            }
            if (stopped()) return;
            state.paths.addAll(children);
            if (!missing.isEmpty()) {
                int done = state.folders, total = done + state.paths.size();
                int count = group.size();
                var batch = new PreviewBatch(g, server, width, this::stopped);
                int failed = batch.generate(missing, value ->
                        update((int) ((100L * done + value * count) / total)));
                if (stopped()) return;
                state.failed += failed;
                state.generated += missing.size() - failed;
            }
            pages.forEach(covers::collect);
            covers.flush();
            for (String path : group) state.paths.remove(path);
            state.folders += group.size();
            long now = android.os.SystemClock.elapsedRealtime();
            if (now >= nextCheckpoint) {
                state.save(root, this::stopped);
                nextCheckpoint = now + 3000;
            }
        }
        covers.finish();
    }

    // 目录读取也只重试一次，取消后不再发送请求。
    private List<Server.Entry> list(String path) throws Exception {
        try {
            return server.list(path);
        } catch (Exception first) {
            if (stopped() || first instanceof InterruptedException) throw first;
            return server.list(path);
        }
    }

    private void update(int value) {
        if (percent >= value || stopped()) return;
        percent = value;
        g.runOnUiThread(() -> {
            if (!cancelled && !g.isDestroyed()) g.generating.refreshProgress(album.key());
        });
    }
}
