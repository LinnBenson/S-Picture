package io.todu.spicture;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;

/** 只记录缺少索引尺寸的封面。磁盘上仅保存标识摘要和高宽比，不保存路径或图像。 */
final class CoverRatios {
    private static final int LIMIT = 256;
    private final LruCache<String, Float> sizes = new LruCache<>(LIMIT);
    private final LruCache<String, Float> folders = new LruCache<>(LIMIT);
    private final SharedPreferences saved;
    private boolean dirty;

    CoverRatios(Context context) {
        saved = context.getSharedPreferences("cover_ratios", Context.MODE_PRIVATE);
    }

    // 在媒体库工作线程预读。升级后已有的加密封面只读文件头，不发起网络请求。
    void prepare(Gallery g) {
        long ticket = CacheCleanup.revision();
        var existing = saved.getAll();
        for (var entry : existing.entrySet()) {
            if (entry.getValue() instanceof Float ratio && Float.isFinite(ratio) && ratio > 0)
                seed(entry.getKey(), ratio, ticket, false);
        }
        if (!existing.isEmpty()) return;
        int remaining = 12;
        for (String album : g.prefs.getAll().keySet()) {
            if (!album.startsWith("net:")) continue;
            Uri uri = g.net.cover(album);
            if (!(CacheCipher.cover(uri) instanceof File file)) continue;
            String key = key(uri, null);
            if (sizes.get(key) != null || !file.isFile()) continue;
            if (g.isDestroyed() || !CacheCleanup.current(ticket) || remaining-- == 0) break;
            try (var input = CacheCipher.input(file)) {
                var options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeStream(input, null, options);
                if (options.outWidth > 0 && options.outHeight > 0)
                    seed(key, (float) options.outHeight / options.outWidth, ticket, true);
            } catch (IOException | RuntimeException ignored) {
                // 文件可能正在被替换，保留正常加载后的尺寸回填。
            }
        }
    }

    private synchronized void seed(String key, float ratio, long ticket, boolean discovered) {
        if (!CacheCleanup.current(ticket) || sizes.get(key) != null) return;
        sizes.put(key, ratio);
        dirty |= discovered;
    }

    static String key(Uri uri, Media media) {
        return media == null ? ThumbnailStore.hash(uri.toString()) : media.contentKey();
    }

    Float get(String key, boolean album) {
        return (album ? sizes : folders).get(key);
    }

    synchronized void remember(String key, float ratio, boolean album) {
        if (!album) {
            folders.put(key, ratio);
            return;
        }
        sizes.put(key, ratio);
        dirty = true;
    }

    // 离开相册首页或进入后台时合并写入已确认的尺寸，淘汰的尺寸随快照一起移除。
    synchronized void flush() {
        if (!dirty) return;
        var edit = saved.edit().clear();
        sizes.snapshot().forEach(edit::putFloat);
        edit.apply();
        dirty = false;
    }

    synchronized void clear() {
        sizes.evictAll();
        folders.evictAll();
        saved.edit().clear().apply();
        dirty = false;
    }
}
