package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.os.Bundle;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/** 只处理系统已批准的移入回收站请求。不依赖缩略图、解码结果或文件路径权限。 */
final class LocalTrash {
    private static final int PAGE = 400;
    private static final String[] FIELDS = {"_id", "is_trashed", "_size", "generation_modified",
            "_display_name", "relative_path"};

    record Result(List<Media> moved, int failed, int unknown) {
        String message() {
            if (failed == 0 && unknown == 0) return tr(R.string.ui_moved_to_trash);
            var parts = new ArrayList<String>();
            if (!moved.isEmpty()) parts.add(tr(R.string.ui_trash_moved_prefix) + moved.size() + tr(R.string.ui_item_unit));
            if (failed > 0) parts.add(failed + tr(R.string.ui_not_moved_to_trash));
            if (unknown > 0) parts.add(unknown + tr(R.string.ui_could_not_be_verified));
            return String.join("，", parts);
        }
    }

    // 同一卷按 ID 分批查询，不扫描整个媒体库，也不把查不到的文件当作成功。
    static Result verify(ContentResolver resolver, List<Media> approved) {
        var volumes = new HashMap<String, List<Media>>();
        for (var item : approved) {
            if (item.remote != null || item.vault != null || item.trash || item.uri == null
                    || !"media".equals(item.uri.getAuthority())) continue;
            try {
                if (ContentUris.parseId(item.uri) < 0) continue;
                String volume = MediaStore.getVolumeName(item.uri);
                volumes.computeIfAbsent(volume, k -> new ArrayList<>()).add(item);
            } catch (IllegalArgumentException | UnsupportedOperationException invalid) {
                // 不对非标准媒体地址发起补写。
            }
        }
        var moved = new ArrayList<Media>();
        int failed = 0;
        for (var group : volumes.entrySet()) {
            var items = group.getValue();
            for (int i = 0; i < items.size(); i += PAGE) {
                var page = items.subList(i, Math.min(items.size(), i + PAGE));
                var retry = new ArrayList<Media>();
                check(resolver, group.getKey(), page, moved, retry);
                if (retry.isEmpty()) continue;
                for (var item : retry) retry(resolver, item);
                var remaining = new ArrayList<Media>();
                check(resolver, group.getKey(), retry, moved, remaining);
                failed += remaining.size();
            }
        }
        return new Result(moved, failed, approved.size() - moved.size() - failed);
    }

    private static void check(ContentResolver resolver, String volume, List<Media> items,
                              List<Media> moved, List<Media> unchanged) {
        var byId = new HashMap<Long, Media>();
        for (var item : items) byId.put(ContentUris.parseId(item.uri), item);
        var args = new Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                "_id IN (" + String.join(",", Collections.nCopies(byId.size(), "?")) + ")");
        args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                byId.keySet().stream().map(String::valueOf).toArray(String[]::new));
        try (var cursor = resolver.query(MediaStore.Files.getContentUri(volume), FIELDS, args, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                Media item = byId.remove(cursor.getLong(0));
                if (item == null || cursor.getLong(2) != item.size) continue;
                if (cursor.getInt(1) == 1) moved.add(item);
                else if (item.modified > 0 && item.modified == cursor.getLong(3)
                        && item.name.equals(cursor.getString(4)) && item.path.equals(cursor.getString(5)))
                    unchanged.add(item);
            }
        } catch (RuntimeException unavailable) {
            // 权限或存储卷发生变化时，未读到的记录保留为未知。
        }
    }

    // 更新时再次限制版本和原位置，防止查询后文件被替换。失败时绝不改用永久删除。
    private static void retry(ContentResolver resolver, Media item) {
        var values = new ContentValues();
        values.put(MediaStore.MediaColumns.IS_TRASHED, 1);
        try {
            resolver.update(item.uri, values,
                    "is_trashed=0 AND generation_modified=? AND _size=? AND _display_name=? AND relative_path=?",
                    new String[]{Long.toString(item.modified), Long.toString(item.size), item.name, item.path});
        } catch (RuntimeException denied) {
            // 部分系统只允许通过系统弹窗操作，以复查结果为准。
        }
    }
}
