package io.todu.spicture;

import java.io.File;

/** 目录卡只引用已经生成的缩略图，不为封面额外访问服务器。偏好中只存路径和版本摘要。 */
final class FolderPreview {
    private static final String PREFIX = "folderPreview:";
    private static final int[] EDGES = {256, 512, 1024};
    private String scope, selected;

    void enter() {
        selected = null;
        scope = null;
    }

    private static String slot(String scope, String path) {
        return PREFIX + scope + "." + ThumbnailStore.hash(path);
    }

    void remember(Gallery g, Media item) {
        if (selected != null || !g.net.folders.inside() || item.removed
                || !item.path.equals(g.net.folders.path())) return;
        // 加载顺序随滚动和缓存命中情况变化，已有封面不随首张加载完成的图片变化。
        String key = slot(item.scope, item.path);
        selected = g.prefs.getString(key, null);
        if (selected != null) return;
        selected = item.contentKey();
        g.prefs.edit().putString(key, selected).apply();
    }

    // 删除旧封面后也走首次选择的路径，已有预览无需重新下载。
    static void ensureCover(Gallery g, Media first) {
        if (first.removed || !first.path.equals(g.net.folders.path())
                || g.prefs.contains(slot(first.scope, first.path))) return;
        if (MediaLoad.previewFile(g, first) != null) g.net.folderPreview.remember(g, first);
        else g.net.previews.requestCover(first);
    }

    // 只核对完整读取的当前子目录。缩略图暂时未写入或被淘汰，不代表原文件已删除。
    static Runnable check(Gallery g, DirectoryScan scan, java.util.List<Media> items) {
        String key = slot(scan.scope, scan.root);
        String saved = g.prefs.getString(key, null);
        if (saved == null) {
            // 首次进入目录且尚无可见预览时，沿用已扫描的条目，不另发目录请求。
            if (items.isEmpty()) return null;
            Media first = items.get(0);
            return () -> ensureCover(g, first);
        }
        String current = null;
        Media match = null;
        for (Media item : items) {
            if (!saved.startsWith(item.thumbnailId() + ".")) continue;
            match = item;
            current = item.contentKey();
            break;
        }
        // 旧封面确实已删除时，直接选取当前列表首项。仅缓存缺失则仍补原文件。
        if (match == null && !items.isEmpty()) {
            match = items.get(0);
            current = match.contentKey();
        }
        Media candidate = match;
        boolean missing = candidate != null && MediaLoad.previewFile(g, candidate) == null;
        if (saved.equals(current) && !missing) return null;
        String replacement = current;
        return () -> {
            if (!saved.equals(g.prefs.getString(key, null))) return;
            if (!saved.equals(replacement)) g.prefs.edit().putString(key, replacement).apply();
            if (missing) g.net.previews.requestCover(candidate);
            g.net.folderPreview.selected = replacement;
        };
    }

    // 应用内改名时沿用原封面，删除其他文件不影响选择。
    static void changed(Gallery g, Media old, Media next) {
        String key = slot(old.scope, old.path);
        String saved = g.prefs.getString(key, null);
        if (saved == null || !saved.startsWith(old.thumbnailId() + ".")) return;
        g.prefs.edit().putString(key, next == null ? null : next.contentKey()).apply();
    }

    record Preview(File file, float ratio) {}

    Preview find(Gallery g, String path) {
        if (scope == null) scope = g.net.cacheScope(g.album);
        String id = g.prefs.getString(slot(scope, path), null);
        if (id == null || !id.startsWith(scope + ".")) return null;
        for (int edge : EDGES) {
            String name = id + "." + edge + ".sealed.thumb";
            File file = g.thumbnails.find(name, null);
            if (file != null) return new Preview(file, g.thumbnails.cachedRatio(name));
        }
        return null;
    }

    // 只解除目录卡和缩略图的关联，不清空目录里每张照片的预览。
    void clearCard(Gallery g, String path) {
        g.prefs.edit().remove(slot(g.net.cacheScope(g.album), path)).apply();
    }

    static void renamed(Gallery g, String scope, String path, String next) {
        String key = slot(scope, path);
        String id = g.prefs.getString(key, null);
        g.prefs.edit().remove(key).putString(slot(scope, next), id).apply();
    }

    static void clear(Gallery g, String scope) {
        String prefix = scope == null ? PREFIX : PREFIX + scope + ".";
        var edit = g.prefs.edit();
        for (String key : g.prefs.getAll().keySet())
            if (key.startsWith(prefix)) edit.remove(key);
        edit.apply();
    }
}
