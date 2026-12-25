package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/** 缩略图只带直属目录摘要，另存父子关系供离线选图，避免记录明文路径。 */
final class RandomFolderCover {
    private static final String PREFIX = "random:";

    private static SharedPreferences parents(Context context, String scope) {
        return context.getSharedPreferences("visibleThumbnailParents-" + scope, Context.MODE_PRIVATE);
    }

    // 同一目录生成多张缩略图时，遇到已有关系就停止向上追溯。
    static void remember(Context context, String scope, String path) {
        if (Server.hiddenDirectory(path)) return;
        var index = parents(context, scope);
        String child = ThumbnailStore.hash(path);
        if (index.contains(child)) return;
        var edit = index.edit();
        link(index, edit, path, child);
        edit.apply();
    }

    // 同一次扫描只提交一次，避免大量子目录触发连续写盘。
    static void rememberChildren(Gallery g, String scope, java.util.List<AlbumFolders.Child> children) {
        if (children.isEmpty()) return;
        var index = parents(g, scope);
        var edit = index.edit();
        for (var child : children) link(index, edit, child.path(), ThumbnailStore.hash(child.path()));
        edit.apply();
    }

    private static void link(SharedPreferences index, SharedPreferences.Editor edit, String path, String child) {
        while (path.length() > 1 && !index.contains(child)) {
            int end = path.lastIndexOf('/', path.length() - 2);
            if (end < 0) break;
            path = path.substring(0, end + 1);
            String parent = ThumbnailStore.hash(path);
            edit.putString(child, parent);
            child = parent;
        }
    }

    static void forget(Gallery g, String scope) {
        parents(g, scope).edit().clear().apply();
    }

    static File file(Gallery g, String id) {
        if (id == null || !id.startsWith(PREFIX)) return null;
        String name = "folder-" + id.substring(PREFIX.length()) + ".sealed.media";
        return new File(g.getCacheDir(), name);
    }

    static boolean cacheFile(String name) {
        return name.length() == 56 && name.startsWith("folder-") && name.endsWith(".sealed.media");
    }

    // 文件名参与加密校验，沿用原名即可将已有副本移入系统可清理的缓存目录。
    static File existing(Gallery g, String id) {
        File target = file(g, id);
        if (target == null || target.isFile()) return target;
        File old = new File(g.getFilesDir(), target.getName());
        return old.isFile() && !old.renameTo(target) ? old : target;
    }

    static boolean remove(Gallery g, String id) {
        File file = existing(g, id);
        if (file == null) return false;
        var edit = g.prefs.edit();
        if (!remove(file, edit)) return false;
        edit.apply();
        return true;
    }

    static boolean remove(File file, SharedPreferences.Editor edit) {
        if (!file.delete() && file.exists()) return false;
        edit.remove(ratioKey(file));
        return true;
    }

    // 独立封面的文件名由随机标识生成，目录改名不会使比例失效。
    private static String ratioKey(File file) {
        return "randomCoverRatio:" + file.getName();
    }

    static float ratio(Gallery g, File file) {
        return g.prefs.getFloat(ratioKey(file), 0);
    }

    static void saveRatio(SharedPreferences.Editor edit, File file, float ratio) {
        if (ratio > 0 && Float.isFinite(ratio)) edit.putFloat(ratioKey(file), ratio);
    }

    static void pick(Gallery g, String album, String path, int token) {
        String scope = g.net.cacheScope(album);
        long ticket = CacheCleanup.revision();
        g.io.execute(() -> {
            var preview = g.thumbnails.randomPreview(scope, ThumbnailStore.hash(path), parents(g, scope));
            String id = preview == null ? null : duplicate(g, preview.file(), ticket);
            boolean saved = id != null;
            g.runOnUiThread(() -> {
                if (g.isDestroyed() || token != g.net.generation || !album.equals(g.album)
                        || ticket != CacheCleanup.revision() || g.net.folderPreview.find(g, path) != null) {
                    if (saved) file(g, id).delete();
                    return;
                }
                if (!saved) {
                    g.toast(tr(preview == null ? R.string.ui_no_available_thumbnail : R.string.ui_save_failed));
                    return;
                }
                g.net.folderPreview.setRandom(g, scope, path, id, preview.ratio());
                if (g.grid.getAdapter() instanceof Tiles tiles) tiles.folderChanged(path, null);
                g.toast(tr(R.string.ui_folder_cover_set));
            });
        });
    }

    // 加密时文件名参与校验，独立封面必须按新文件名重新封装。
    static String duplicate(Gallery g, File source, long ticket) {
        String id = PREFIX + UUID.randomUUID();
        return copy(g, source, file(g, id), ticket) ? id : null;
    }

    private static boolean copy(Gallery g, File source, File target, long ticket) {
        File temp = null;
        try {
            temp = CacheParts.create("cover-thumb-", "", g.getCacheDir());
            try (var in = CacheCipher.input(source); var out = CacheCipher.output(temp, target)) {
                CacheCipher.copy(in, out);
            }
            return CacheCleanup.publish(ticket, temp, target);
        } catch (IOException | RuntimeException unavailable) {
            return false;
        } finally {
            CacheParts.finish(temp);
        }
    }
}
