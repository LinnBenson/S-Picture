package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.io.File;

/** 目录卡只引用已经生成的缩略图，不为封面额外访问服务器。偏好中只存路径和版本摘要。 */
final class FolderPreview {
    private static final String PREFIX = "folderPreview:";
    private static final String MANUAL = "manual:";
    private static final int[] EDGES = {256, 512, 1024};
    private String scope, selected;

    void enter() {
        selected = null;
        scope = null;
    }

    private static String slot(String scope, String path) {
        return PREFIX + scope + "." + ThumbnailStore.hash(path);
    }

    // 只允许当前目录的直属文件作为目录封面，避免跨层级误设。
    static boolean canChoose(Gallery g, Media item) {
        return item.remote != null && !item.removed && g.net.server != null && g.album != null
                && g.net.folders.inside() && g.net.folders.path().equals(item.path)
                && g.net.cacheScope(g.album).equals(item.scope);
    }

    void choose(Gallery g, Media item) {
        if (!canChoose(g, item)) return;
        String key = slot(item.scope, item.path);
        selected = item.contentKey();
        g.prefs.edit().putString(key, selected).putBoolean(MANUAL + key, true).apply();
        if (MediaLoad.previewFile(g, item) == null) g.net.previews.requestCover(item);
        g.toast(tr(R.string.ui_folder_cover_set));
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
        boolean removed = match == null;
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
            if (!saved.equals(replacement)) {
                var edit = g.prefs.edit().putString(key, replacement);
                if (removed) edit.remove(MANUAL + key);
                edit.apply();
            }
            if (missing) g.net.previews.requestCover(candidate);
            g.net.folderPreview.selected = replacement;
        };
    }

    // 应用内改名时沿用原封面，删除其他文件不影响选择。
    static void changed(Gallery g, Media old, Media next) {
        String key = slot(old.scope, old.path);
        String saved = g.prefs.getString(key, null);
        if (saved == null || !saved.startsWith(old.thumbnailId() + ".")) return;
        var edit = g.prefs.edit().putString(key, next == null ? null : next.contentKey());
        if (next == null) edit.remove(MANUAL + key);
        edit.apply();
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
    void resetCover(Gallery g, String path) {
        String key = slot(g.net.cacheScope(g.album), path);
        g.prefs.edit().remove(key).remove(MANUAL + key).apply();
    }

    static void renamed(Gallery g, String scope, String path, String next) {
        String key = slot(scope, path);
        String id = g.prefs.getString(key, null);
        String target = slot(scope, next);
        var edit = g.prefs.edit().remove(key).remove(MANUAL + key).putString(target, id);
        if (g.prefs.contains(MANUAL + key)) edit.putBoolean(MANUAL + target, true);
        else edit.remove(MANUAL + target);
        edit.apply();
    }

    static void clear(Gallery g, String scope) {
        String prefix = scope == null ? PREFIX : PREFIX + scope + ".";
        var edit = g.prefs.edit();
        for (String key : g.prefs.getAll().keySet())
            // 清缓存保留手动选择，移除网络相册时一并删除。
            if (key.startsWith(prefix) && (scope != null || !g.prefs.contains(MANUAL + key)))
                edit.remove(key).remove(MANUAL + key);
        edit.apply();
    }
}
