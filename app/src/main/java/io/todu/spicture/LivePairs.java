package io.todu.spicture;

import android.provider.MediaStore;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

/** 列表加载只按目录收集候选视频，照片进入可见区域后才读取配对信息。 */
final class LivePairs {
    private final Map<String, List<Media>> movies = new HashMap<>();

    LivePairs(List<Media> items) {
        for (Media item : items) {
            if (!item.trash && item.video() && ("video/quicktime".equals(item.mime)
                    || item.name.regionMatches(true, item.name.length() - 4, ".mov", 0, 4)))
                movies.computeIfAbsent(item.path, key -> new ArrayList<>()).add(item);
        }
    }

    // 增量扫描可能复用旧照片对象，仅在对应目录的视频集合变化后重新核对。
    void refresh(List<Media> items, LivePairs previous) {
        Set<String> changed = new HashSet<>(previous.movies.keySet());
        changed.addAll(movies.keySet());
        changed.removeIf(path -> Objects.equals(previous.movies.get(path), movies.get(path)));
        if (changed.isEmpty()) return;
        for (Media item : items) {
            if (item.motion < 0 && !item.video() && changed.contains(item.path)) {
                item.pairedVideo = null;
                item.motion = 0;
            }
        }
    }

    void detect(Gallery g, Media photo, byte[] head, int count) throws IOException {
        var candidates = movies.get(photo.path);
        if (candidates == null || photo.vault != null || photo.trash) return;
        // 优先复用刚刚解析安卓实况时读到的文件头，HEIF 的 EXIF 可能位于更靠后的位置。
        String id = LivePairId.photo(head, count);
        if (id == null && !"image/jpeg".equals(photo.mime)) id = photoId(g, photo);
        if (id == null) return;
        // 优先查找同名文件。本机允许照片被单独改名，网络相册避免遍历下载全目录的视频头。
        for (int pass = 0; pass < (photo.remote == null ? 2 : 1); pass++) {
            for (Media video : candidates) {
                if (video.removed || !video.scope.equals(photo.scope) || video.size <= 0) continue;
                if (photo.remote == null && !MediaStore.getVolumeName(photo.uri)
                        .equals(MediaStore.getVolumeName(video.uri))) continue;
                if (sameStem(photo.name, video.name) != (pass == 0)) continue;
                try {
                    if (matches(g, video, id, g.net.server)) {
                        photo.pairedVideo = video;
                        return;
                    }
                } catch (IOException ignored) {
                    // 某个候选文件损坏时继续核对其他视频。
                }
            }
        }
    }

    private static boolean sameStem(String a, String b) {
        int dot = a.lastIndexOf('.');
        return dot > 0 && dot == b.lastIndexOf('.') && a.regionMatches(true, 0, b, 0, dot);
    }

    static String photoId(Gallery g, Media photo) throws IOException {
        try (var in = g.getContentResolver().openInputStream(photo.uri)) {
            return in == null ? null : LivePairId.photo(in);
        }
    }

    static String localId(FileInputStream file, long size) throws IOException {
        return LivePairId.movie((pos, bytes, offset, count) ->
                file.getChannel().read(ByteBuffer.wrap(bytes, offset, count), pos), size);
    }

    private static boolean matches(Gallery g, Media video, String id, Server server) throws IOException {
        if (id == null || video.removed) return false;
        String found = video.liveId;
        if (found == null) {
            if (video.remote == null) {
                try (var in = g.getContentResolver().openInputStream(video.uri)) {
                    if (!(in instanceof FileInputStream file)) return false;
                    found = localId(file, video.size);
                }
            } else {
                if (server == null || g.album == null || !video.scope.equals(g.net.cacheScope(g.album)))
                    return false;
                try (var source = server.source(video.remote, video.size, g::isDestroyed)) {
                    found = LivePairId.movie(source::readAt, video.size);
                }
            }
            video.liveId = found == null ? "" : found;
        }
        return id.equalsIgnoreCase(found);
    }
}
