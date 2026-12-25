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

    static String slot(String scope, String path) {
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
        RandomFolderCover.remove(g, g.prefs.getString(key, null));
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
        File independent = RandomFolderCover.existing(g, saved);
        if (independent != null && independent.isFile()) return null;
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
                RandomFolderCover.remove(g, saved);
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
        return lookup(g, scope, g.prefs.getString(slot(scope, path), null));
    }

    static Preview lookup(Gallery g, String scope, String id) {
        File independent = RandomFolderCover.existing(g, id);
        if (independent != null) return independent.isFile()
                ? new Preview(independent, RandomFolderCover.ratio(g, independent)) : null;
        if (id == null || !id.startsWith(scope + ".")) return null;
        for (int edge : EDGES) {
            String name = id + "." + edge + ".sealed.thumb";
            File file = g.thumbnails.find(name, null);
            if (file != null) return new Preview(file, g.thumbnails.cachedRatio(name));
        }
        return null;
    }

    void setRandom(Gallery g, String scope, String path, String id, float ratio) {
        String key = slot(scope, path);
        RandomFolderCover.remove(g, g.prefs.getString(key, null));
        var edit = g.prefs.edit().putString(key, id).putBoolean(MANUAL + key, true);
        RandomFolderCover.saveRatio(edit, RandomFolderCover.file(g, id), ratio);
        edit.apply();
    }

    // 批量补齐的独立封面属于自动缓存，用户指定的同一文件更新版本时保留手动标记。
    static void install(Gallery g, android.content.SharedPreferences.Editor edit, String key,
                        String id, Preview copy, boolean preferred) {
        RandomFolderCover.remove(g, g.prefs.getString(key, null));
        edit.putString(key, id);
        if (!preferred) edit.remove(MANUAL + key);
        if (copy != null) RandomFolderCover.saveRatio(edit, RandomFolderCover.file(g, id), copy.ratio());
    }

    // 老封面在首次解码后补记尺寸。卡片复用或用户更换封面时丢弃过期回调。
    void measured(Gallery g, String path, File file, float ratio) {
        if (scope == null) return;
        String id = g.prefs.getString(slot(scope, path), null);
        if (!file.equals(RandomFolderCover.existing(g, id))) return;
        var edit = g.prefs.edit();
        RandomFolderCover.saveRatio(edit, file, ratio);
        edit.apply();
    }

    // 清理期间可能改名或重新选图，只处理确认时的随机副本，不删除下级目录的原缩略图。
    static ThumbnailStore.ClearResult clearRandom(Gallery g, String key, String id, ThumbnailStore.ClearResult result) {
        if (result == null || key == null || id == null || !id.equals(g.prefs.getString(key, null))) return result;
        File file = RandomFolderCover.existing(g, id);
        if (file == null) return result;
        boolean existed = file.isFile();
        if (!RandomFolderCover.remove(g, id))
            return new ThumbnailStore.ClearResult(result.deleted(), result.failed() + 1);
        g.prefs.edit().remove(key).remove(MANUAL + key).apply();
        return existed ? new ThumbnailStore.ClearResult(result.deleted() + 1, result.failed()) : result;
    }

    // 还原时只删除独立副本，保留原缩略图。
    void resetCover(Gallery g, String path) {
        String key = slot(g.net.cacheScope(g.album), path);
        RandomFolderCover.remove(g, g.prefs.getString(key, null));
        g.prefs.edit().remove(key).remove(MANUAL + key).apply();
    }

    static void renamed(Gallery g, String scope, String path, String next) {
        String key = slot(scope, path);
        String id = g.prefs.getString(key, null);
        String target = slot(scope, next);
        if (!key.equals(target)) RandomFolderCover.remove(g, g.prefs.getString(target, null));
        var edit = g.prefs.edit().remove(key).remove(MANUAL + key).putString(target, id);
        if (g.prefs.contains(MANUAL + key)) edit.putBoolean(MANUAL + target, true);
        else edit.remove(MANUAL + target);
        edit.apply();
    }

    // 清缩略图时仅删除独立随机副本，指定原文件的封面仍可在生成缩略图后恢复。
    static ThumbnailStore.ClearResult clearRandoms(Gallery g, String scope, ThumbnailStore.ClearResult result) {
        return clearEntries(g, scope, true, result);
    }

    static boolean clear(Gallery g, String scope) {
        if (scope != null) RandomFolderCover.forget(g, scope);
        return clearEntries(g, scope, false, new ThumbnailStore.ClearResult(0, 0)).failed() == 0;
    }

    private static ThumbnailStore.ClearResult clearEntries(Gallery g, String scope, boolean randomOnly,
                                                           ThumbnailStore.ClearResult result) {
        String prefix = scope == null ? PREFIX : PREFIX + scope + ".";
        var edit = g.prefs.edit();
        int deleted = result.deleted(), failed = result.failed();
        for (var entry : g.prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(prefix) || !(entry.getValue() instanceof String id)) continue;
            File file = RandomFolderCover.existing(g, id);
            if (file != null) {
                boolean existed = file.isFile();
                if (!RandomFolderCover.remove(file, edit)) {
                    failed++;
                    continue;
                }
                if (existed) deleted++;
            } else if (randomOnly || scope == null && g.prefs.contains(MANUAL + key)) continue;
            edit.remove(key).remove(MANUAL + key);
        }
        edit.apply();
        return new ThumbnailStore.ClearResult(deleted, failed);
    }
}
