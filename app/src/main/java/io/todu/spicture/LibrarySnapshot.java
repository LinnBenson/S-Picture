package io.todu.spicture;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.provider.MediaStore;
import android.util.LongSparseArray;

import java.time.ZoneId;
import java.util.*;

/** 只在当前活动内保留已应用的版本，取消或失败的查询不能推进水位。 */
record LibrarySnapshot(List<Media> items, Map<String, Stamp> volumes, ZoneId zone) {
    record Stamp(String version, long generation) {}

    // 先取版本再查数据，读取期间发生的写入仍能在下一轮被发现。
    static Map<String, Stamp> stamps(Context context) {
        Map<String, Stamp> stamps = new HashMap<>();
        try {
            for (String volume : MediaStore.getExternalVolumeNames(context)) {
                stamps.put(volume, new Stamp(MediaStore.getVersion(context, volume),
                        MediaStore.getGeneration(context, volume)));
            }
            return stamps;
        } catch (RuntimeException unavailable) {
            return Map.of();
        }
    }

    static LibrarySnapshot read(Context context, LibrarySnapshot previous, Map<String, Stamp> stamps) {
        var resolver = context.getContentResolver();
        var zone = ZoneId.systemDefault();
        if (previous != null && !stamps.isEmpty() && zone.equals(previous.zone)
                && stamps.keySet().equals(previous.volumes.keySet())) {
            if (stamps.equals(previous.volumes)) return previous;
            try {
                var updated = previous.merge(resolver, stamps);
                if (updated != null) return new LibrarySnapshot(updated, stamps, zone);
            } catch (RuntimeException unavailable) {
                stamps = Map.of();
            }
        }
        return new LibrarySnapshot(Media.read(resolver, "external", null), stamps, zone);
    }

    // 首屏可能跳过了隐藏相册和回收站，按媒体地址复用，避免重复解码已显示的照片。
    void reusePreview(List<Media> first) {
        if (first.isEmpty()) return;
        var byUri = new HashMap<android.net.Uri, Media>();
        for (Media item : first) byUri.put(item.uri, item);
        long oldest = first.get(first.size() - 1).time;
        for (int i = 0; i < items.size() && !byUri.isEmpty(); i++) {
            Media item = items.get(i);
            if (item.time < oldest) break;
            Media old = byUri.remove(item.uri);
            if (old != null) reuse(i, old);
        }
    }

    // 部分媒体权限下只能全量查询。复用首尾连续的未变项目，避免重绑整屏和额外建立索引。
    void reuseUnchanged(LibrarySnapshot before) {
        if (!zone.equals(before.zone)) return;
        int count = Math.min(items.size(), before.items.size());
        int first = 0;
        while (first < count && reuse(first, before.items.get(first))) first++;
        for (int i = 1; i <= count - first; i++) {
            if (!reuse(items.size() - i, before.items.get(before.items.size() - i))) break;
        }
    }

    private boolean reuse(int index, Media old) {
        Media item = items.get(index);
        if (old.removed || old.modified != item.modified || old.favorite != item.favorite
                || old.trash != item.trash || old.size != item.size || old.time != item.time
                || old.hasCaptureTime != item.hasCaptureTime
                || old.width != item.width || old.height != item.height || !old.uri.equals(item.uri)
                || !old.name.equals(item.name) || !old.path.equals(item.path) || !old.mime.equals(item.mime))
            return false;
        items.set(index, old);
        return true;
    }

    private List<Media> merge(ContentResolver resolver, Map<String, Stamp> stamps) {
        Map<String, LongSparseArray<Boolean>> changed = new HashMap<>();
        for (var pair : stamps.entrySet()) {
            String volume = pair.getKey();
            var before = volumes.get(volume);
            var now = pair.getValue();
            if (!Objects.equals(before.version, now.version) || now.generation < before.generation)
                return null;
            if (now.equals(before)) continue;
            // 删除没有新行可查，只在发生变化的卷上核对 ID 和代次。
            var live = new LongSparseArray<Boolean>();
            try (var cursor = resolver.query(MediaStore.Files.getContentUri(volume),
                    new String[]{"_id", "generation_modified"}, Media.queryArgs(null), null)) {
                if (cursor == null) return null;
                while (cursor.moveToNext()) {
                    if (cursor.getLong(1) <= before.generation) live.put(cursor.getLong(0), Boolean.TRUE);
                }
            }
            changed.put(volume, live);
        }
        // 两次查询之间也可能发生修改，先移除新行对应的旧 ID，避免重复显示。
        var result = new ArrayList<Media>(items.size());
        var updates = new ArrayList<Media>();
        for (var pair : changed.entrySet()) {
            String volume = pair.getKey();
            var rows = Media.read(resolver, volume, volumes.get(volume).generation);
            for (var row : rows) pair.getValue().remove(ContentUris.parseId(row.uri));
            updates.addAll(rows);
        }
        for (var item : items) {
            var live = changed.get(MediaStore.getVolumeName(item.uri));
            if (live == null || live.indexOfKey(ContentUris.parseId(item.uri)) >= 0) result.add(item);
        }
        result.addAll(updates);
        result.sort(Comparator.comparingLong((Media m) -> m.time).reversed());
        return result;
    }

    Map<String, List<Media>> group(Set<String> locked) {
        Map<String, List<Media>> albums = new LinkedHashMap<>();
        var favorites = new ArrayList<Media>();
        var trash = new ArrayList<Media>();
        albums.put("收藏", favorites);
        albums.put("已删除", trash);
        for (var item : items) {
            if (item.trash) {
                trash.add(item);
                continue;
            }
            if (item.favorite && !locked.contains(item.path)) favorites.add(item);
            albums.computeIfAbsent(item.path, key -> new ArrayList<>()).add(item);
        }
        return albums;
    }
}
