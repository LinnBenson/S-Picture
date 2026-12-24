package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.io.File;
import java.util.List;

/** 封面偏好与相册排序、网络凭据分开保存。 */
final class AlbumCovers {
    static String slot(String album) {
        return "cover:" + album;
    }

    static boolean hasLocalCover(Gallery g, String key) {
        return !key.startsWith("net:") && g.prefs.contains(slot(key));
    }

    // 即使原封面已移走，也要清除偏好，避免文件恢复后再次显示旧封面。
    static void resetLocal(Gallery g, String key) {
        if (!hasLocalCover(g, key)) return;
        g.prefs.edit().remove(slot(key)).apply();
        refresh(g, key);
        g.toast(tr(R.string.ui_cover_restored));
    }

    static void refresh(Gallery g, String key) {
        if (g.isDestroyed() || g.grid == null
                || !(g.grid.getAdapter() instanceof Tiles tiles) || !tiles.albums) return;
        tiles.folderChanged(key, null);
    }

    static Media local(Gallery g, String key, List<Media> items) {
        if (items.isEmpty()) return null;
        String uri = g.prefs.getString(slot(key), null);
        if (uri != null) {
            for (Media item : items)
                if (item.uri != null && uri.equals(item.uri.toString())) return item;
        }
        // 原件已移动、被删除或暂时没有读取权限时，回退到默认封面。
        return items.get(0);
    }

    static void set(Gallery g, Media item) {
        if (item.remote == null) {
            String key = g.album == null ? item.path : g.album;
            g.prefs.edit().putString(slot(key), item.uri.toString()).apply();
            g.toast(tr(R.string.ui_album_cover_set));
            return;
        }
        String key = g.album;
        Server server = g.net.server;
        if (server == null || key == null || !item.scope.equals(g.net.cacheScope(key))) {
            g.toast(tr(R.string.ui_reopen_the_network_album));
            return;
        }
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, tr(R.string.ui_setting_cover));
        var progress = new android.widget.ProgressBar(g);
        body.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        body.addView(progress, g.dp(32), g.dp(32));
        dialog.present(body, true);
        String relative = item.remote.substring(g.net.path.length());
        File target = chosen(g, item.scope, relative);
        File cached = RemoteActions.localFile(g, item);
        g.io.execute(() -> {
            var entry = new Server.Entry(item.name, false, item.time, item.size);
            boolean saved = NetworkCover.write(g, server, item.path, entry, target, cached);
            g.runOnUiThread(() -> {
                if (g.isDestroyed() || !dialog.isShowing()) return;
                dialog.dismiss();
                if (!saved || server != g.net.server || !key.equals(g.album)) {
                    g.toast(tr(R.string.ui_could_not_set_cover));
                    return;
                }
                String previous = g.prefs.getString(slot(key), null);
                g.prefs.edit().putString(slot(key), relative).apply();
                if (previous != null && !previous.equals(relative))
                    g.io.execute(() -> chosen(g, item.scope, previous).delete());
                g.toast(tr(R.string.ui_album_cover_set));
            });
        });
    }

    static File chosen(Gallery g, String scope, String name) {
        return NetworkCover.file(g, scope + "-" + ThumbnailStore.hash(name));
    }
}
