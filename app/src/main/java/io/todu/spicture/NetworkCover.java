package io.todu.spicture;

import android.graphics.Bitmap;

import org.json.JSONArray;

import java.io.File;
import java.util.List;
import java.util.function.BooleanSupplier;

/** 网络相册封面仅保存缩小后的画面，手选封面继续按原路径关联。 */
final class NetworkCover {
    private static final int EDGE = 1024;

    static File file(Gallery g, String scope) {
        return new File(g.getCacheDir(), "cover-" + scope + ".sealed.media");
    }

    // 自动封面只记录来源摘要，避免删除同相册的其他照片时重下封面。
    private static String source(File file) {
        return "coverSource:" + file.getName();
    }

    private static boolean store(Gallery g, long ticket, File temp, File target, String automaticPath,
                                 BooleanSupplier obsolete) {
        synchronized (CacheCleanup.class) {
            if (obsolete.getAsBoolean() || !CacheCleanup.publish(ticket, temp, target)) return false;
            if (automaticPath != null)
                g.prefs.edit().putString(source(target), ThumbnailStore.hash(automaticPath)).apply();
            return true;
        }
    }

    static void removeAlbum(Gallery g, String scope) {
        var automatic = file(g, scope);
        synchronized (CacheCleanup.class) {
            automatic.delete();
            g.prefs.edit().remove(source(automatic)).apply();
        }
        CacheCleanup.remove(g.getCacheDir(), name -> name.startsWith("cover-" + scope + "-")
                && name.endsWith(".sealed.media"));
    }

    // 自选封面按相对路径加密，文件名变化后要用新路径重新封装。
    static void renamed(Gallery g, String key, String root, Media old, Media next) {
        updatePath(g, key, root, old.scope, old.remote, next.remote);
    }

    static void folderRenamed(Gallery g, String key, String root, String scope, String from, String to) {
        String selected = g.prefs.getString(AlbumCovers.slot(key), null);
        if (selected == null || !(root + selected).startsWith(from)) return;
        updatePath(g, key, root, scope, root + selected, to + (root + selected).substring(from.length()));
    }

    private static void updatePath(Gallery g, String key, String root, String scope,
                                   String originalPath, String newPath) {
        if (!scope.equals(g.net.cacheScope(key))) return;
        var automatic = file(g, scope);
        String slot = AlbumCovers.slot(key);
        String before = originalPath.substring(root.length());
        String after = newPath.substring(root.length());
        synchronized (CacheCleanup.class) {
            if (ThumbnailStore.hash(originalPath).equals(g.prefs.getString(source(automatic), null)))
                g.prefs.edit().putString(source(automatic), ThumbnailStore.hash(newPath)).apply();
            if (!before.equals(g.prefs.getString(slot, null))) return;
            g.prefs.edit().putString(slot, after).apply();
        }
        File original = AlbumCovers.chosen(g, scope, before);
        File target = AlbumCovers.chosen(g, scope, after);
        long ticket = CacheCleanup.revision();
        File temp = null;
        try {
            temp = CacheParts.create("cover-net-", "", g.getCacheDir());
            try (var in = CacheCipher.input(original); var out = CacheCipher.output(temp, target)) {
                CacheCipher.copy(in, out);
            }
            CacheCleanup.publish(ticket, temp, target);
        } catch (java.io.IOException ignored) {
            // 缓存已清理时，下次进入相册按新路径补建封面。
        } finally {
            CacheParts.finish(temp);
            original.delete();
        }
    }

    static void removeItems(Gallery g, String key, String scope, String root, java.util.Set<String> ids) {
        if (!scope.equals(g.net.cacheScope(key))) return;
        String slot = AlbumCovers.slot(key);
        String selected = g.prefs.getString(slot, null);
        if (selected != null && ids.contains(scope + "." + ThumbnailStore.hash(root + selected))) {
            AlbumCovers.chosen(g, scope, selected).delete();
            g.prefs.edit().remove(slot).apply();
        }
        var automatic = file(g, scope);
        synchronized (CacheCleanup.class) {
            String hash = g.prefs.getString(source(automatic), null);
            // 旧封面未记录来源，失效后由当前相册重新选取。
            if (hash == null || ids.contains(scope + "." + hash)) {
                automatic.delete();
                g.prefs.edit().remove(source(automatic)).apply();
            }
        }
    }

    // 与相册的时间降序一致，同一时间保留服务器返回的第一项。
    static Server.Entry coverEntry(List<Server.Entry> entries) {
        Server.Entry photo = null, video = null;
        for (var entry : entries) {
            if (entry.directory() || (photo != null && entry.time() <= photo.time())) continue;
            String type = entry.mime();
            if (type == null) continue;
            if (type.startsWith("image/")) photo = entry;
            else if (type.startsWith("video/") && (video == null || entry.time() > video.time()))
                video = entry;
        }
        return photo != null ? photo : video;
    }

    // 选择过目录时接管已有连接，直接填写共享路径时才单独连接。
    static void create(Gallery g, String key, String data, NetworkLogin secret, Server selected,
            Server.Entry selectedEntry) {
        long ticket = CacheCleanup.revision();
        String scope = g.net.cacheScope(key);
        int depth = ScanRange.saved(g, key);
        File target = file(g, scope);
        BooleanSupplier obsolete = () -> g.isDestroyed() || Thread.currentThread().isInterrupted()
                || !CacheCleanup.current(ticket) || !data.equals(g.prefs.getString(key, null))
                || g.prefs.contains(AlbumCovers.slot(key));
        g.io.execute(() -> {
            Server source = selected;
            try {
                if (obsolete.getAsBoolean() || target.exists() || key.equals(g.net.readingAlbum)) return;
                var config = new JSONArray(data);
                String path = config.getString(3);
                Server.Entry candidate = selectedEntry;
                java.util.List<Server.Entry> initial = null;
                if (source == null) {
                    boolean ssh = config.getBoolean(0);
                    source = new Server(AddressList.read(config),
                            config.optBoolean(5, false), key);
                    initial = source.openAlbum(g, ssh, config.getString(2), secret, path);
                    candidate = null;
                }
                if (candidate == null) {
                    // 根目录没有媒体时沿用相册的层数限制，找到可用目录就停止。
                    var scan = new DirectoryScan(key, scope, data, source, 0, path, depth);
                    // 打开同一相册后由正常扫描接手，避免两套连接重复枚举。
                    while (!obsolete.getAsBoolean() && !g.net.previews.paused()
                            && !key.equals(g.net.readingAlbum)) {
                        try {
                            var entries = initial == null ? source.list(path) : initial;
                            initial = null;
                            candidate = coverEntry(entries);
                            if (candidate != null) break;
                            scan.enqueue(scan.parse(path, entries));
                        } catch (Exception unavailable) {
                            // 单个目录无访问权限时继续查找同层其他目录。
                        }
                        if (!scan.hasNext()) return;
                        path = scan.next();
                    }
                }
                if (candidate == null || obsolete.getAsBoolean() || target.exists()
                        || !write(g, source, path, candidate, target, false, DirectoryScan.media(scope, path, candidate), obsolete, null)) return;
                publish(g, key, data, target);
            } catch (Exception ignored) {
                // 封面不可用不影响相册，下次打开目录时再尝试。
            } finally {
                if (source != null) source.close();
            }
        });
    }

    static void publish(Gallery g, String key, String data, File target) {
        g.runOnUiThread(() -> {
            if (!data.equals(g.prefs.getString(key, null))) {
                target.delete();
                return;
            }
            AlbumCovers.refresh(g, key);
        });
    }

    // 照片和视频都可以复用已经生成的缩略图，避免为封面重复下载。
    static boolean usePreview(Gallery g, Media item) {
        long ticket = CacheCleanup.revision();
        String key = item.autoCoverAlbum;
        if (key == null || item.removed) return false;
        String data = g.prefs.getString(key, null);
        if (data == null || !item.scope.equals(g.net.cacheScope(key))
                || g.prefs.contains(AlbumCovers.slot(key))) return false;
        File target = file(g, item.scope);
        if (target.isFile()) return true;
        File preview = MediaLoad.previewFile(g, item);
        if (preview == null) return false;
        File temp = null;
        try {
            temp = CacheParts.create("cover-net-", "", g.getCacheDir());
            try (var in = CacheCipher.input(preview); var out = CacheCipher.output(temp, target)) {
                CacheCipher.copy(in, out);
            }
            if (!store(g, ticket, temp, target, item.remote,
                    () -> item.removed || !data.equals(g.prefs.getString(key, null)))) return false;
            publish(g, key, data, target);
            return true;
        } catch (java.io.IOException unavailable) {
            return false;
        } finally {
            CacheParts.finish(temp);
        }
    }

    static boolean write(Gallery g, Server server, String path, Server.Entry entry,
            File target, File local) {
        return write(g, server, path, entry, target, true, null, () -> false, local);
    }

    static boolean write(Gallery g, Server server, String path, Server.Entry entry,
            File target, BooleanSupplier obsolete) {
        return write(g, server, path, entry, target, false, null, obsolete, null);
    }

    private static boolean write(Gallery g, Server server, String path, Server.Entry entry,
            File target, boolean explicit, Media automatic, BooleanSupplier obsolete, File local) {
        File temp = null;
        long ticket = CacheCleanup.revision();
        String remote = path + entry.name();
        var session = g.net.previews.session();
        java.util.function.BooleanSupplier cancelled =
                () -> ticket != CacheCleanup.revision() || obsolete.getAsBoolean() || g.isDestroyed() || (!explicit && (session.ended || g.net.previews.paused()));
        try {
            temp = CacheParts.create("cover-net-", "", g.getCacheDir());
            Bitmap frame;
            if (entry.mime().startsWith("video/")) {
                frame = RemotePreview.video(g, server, remote, entry.size(), automatic, EDGE, cancelled);
            } else {
                try (var source = server.source(remote, entry.size(), cancelled).preview().reuse(new VideoRanges(3))) {
                    frame = local != null && local.isFile()
                            ? OriginalPreview.load(g, source, local, EDGE, cancelled, entry.mime()) : null;
                    if (frame == null && !cancelled.getAsBoolean()) {
                        if (MediaFormats.specialImage(entry.mime())) {
                            frame = OriginalPreview.special(g, source, EDGE, cancelled, entry.mime());
                        } else {
                            frame = RemotePreview.image(source, EDGE, null);
                            if (frame == null && !cancelled.getAsBoolean())
                                frame = OriginalPreview.load(g, source, null, EDGE, cancelled, entry.mime());
                        }
                    }
                }
            }
            if (frame == null) return false;
            frame = RemotePreview.fit(frame, EDGE);
            try (var out = CacheCipher.output(temp, target)) {
                if (cancelled.getAsBoolean()) return false;
                // 新建相册时只编码一次，列表复用缩略图，封面仍按自己的文件名加密。
                File preview = null;
                if (automatic != null) {
                    String name = MediaLoad.name(automatic, EDGE);
                    g.thumbnails.previewWriter(automatic, name).forCover().savePreview(frame, cancelled);
                    preview = g.thumbnails.find(name, automatic);
                }
                if (preview != null) {
                    try (var in = CacheCipher.input(preview)) {
                        CacheCipher.copy(in, out);
                    }
                } else if (cancelled.getAsBoolean() || !PreviewEncoding.write(frame, remote,
                        entry.mime().startsWith("video/"), true, out)) return false;
            } finally {
                frame.recycle();
            }
            // 读取中断时不发布残缺的封面。
            return store(g, ticket, temp, target, automatic != null ? remote : null, cancelled);
        } catch (Exception ignored) {
            return false;
        } finally {
            CacheParts.finish(temp);
        }
    }
}
