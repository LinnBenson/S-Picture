package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.concurrent.*;

/** 后台连接与浏览连接独立。手动生成覆盖整个相册，只补当前文件版本缺失的缩略图。 */
final class AlbumPreviewRun {
    private final Gallery g;
    private final SavedConnection album;
    private final String scope;
    private final int width;
    private final long ticket = CacheCleanup.revision();
    final Server server;
    FutureTask<Void> work;
    volatile int percent = -1;
    private volatile boolean cancelled, connecting;
    private int skipped;

    AlbumPreviewRun(Gallery g, SavedConnection album) {
        this.g = g;
        this.album = album;
        scope = g.net.cacheScope(album.key());
        server = new Server(album.endpoints(), album.literal());
        width = g.grid != null && g.grid.getAdapter() instanceof Tiles tiles
                ? Math.max(1, (g.grid.getWidth() - g.grid.getPaddingLeft() - g.grid.getPaddingRight())
                        / tiles.columns - g.dp(6)) : 512;
    }

    void cancel() {
        cancelled = true;
        work.cancel(true);
        // 手动任务独占连接。包含 SMB 目录枚举在内的阻塞请求由专用关闭队列中止。
        if (connecting) server.abortTransfer();
    }

    private boolean stopped() {
        return cancelled || Thread.currentThread().isInterrupted() || !CacheCleanup.current(ticket);
    }

    String generate(NetworkLogin entered) {
        try (server) {
            NetworkLogin secret = entered == null ? album.login(g) : entered;
            if (secret == null) return tr(R.string.ui_sign_in_to_the_network_album);
            connecting = true;
            if (stopped()) return tr(R.string.ui_thumbnail_generation_stopped);
            server.connect(g, album.ssh(), album.user(), secret);
            if (stopped()) return tr(R.string.ui_thumbnail_generation_stopped);
            g.thumbnails.open();
            var missing = scan(new org.json.JSONArray(album.data()).getString(3));
            if (stopped()) return tr(R.string.ui_thumbnail_generation_stopped);
            if (missing.isEmpty() && skipped == 0) return tr(R.string.ui_no_thumbnails_needed);
            var batch = new PreviewBatch(g, server, width, this::stopped);
            int failed = batch.generate(missing, this::update);
            if (stopped()) return tr(R.string.ui_thumbnail_generation_stopped);
            String message = tr(R.string.ui_generated) + (missing.size() - failed) + tr(R.string.ui_thumbnails);
            if (failed > 0) message += "，" + failed + tr(R.string.ui_failed);
            if (skipped > 0) message += "，" + skipped + tr(R.string.ui_folders_unread);
            return message;
        } catch (Exception failure) {
            return stopped() ? tr(R.string.ui_thumbnail_generation_stopped) : tr(R.string.ui_check_the_connection_and_folder_permissions);
        }
    }

    private List<Media> scan(String root) throws Exception {
        // 首页长按生成时包含所有子目录，浏览页的层数只决定哪些内容合并显示。
        var scan = new DirectoryScan(album.key(), scope, album.data(), server, 0, root, ScanRange.ALL);
        var missing = new ArrayList<Media>();
        var seen = new HashSet<String>();
        String path = root;
        while (!stopped()) {
            try {
                var entries = list(path);
                if (stopped()) break;
                var page = scan.parse(path, entries);
                scan.enqueue(page);
                for (var item : page.media()) {
                    if (stopped()) break;
                    if (seen.add(item.remote) && !g.thumbnails.hasPreview(item)) missing.add(item);
                }
            } catch (Exception failure) {
                if (root.equals(path)) throw failure;
                skipped++;
            }
            if (!scan.hasNext()) break;
            path = scan.next();
        }
        return missing;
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
        if (percent == value || stopped()) return;
        percent = value;
        g.runOnUiThread(() -> {
            if (!cancelled && !g.isDestroyed()) g.generating.refreshProgress(album.key());
        });
    }
}
