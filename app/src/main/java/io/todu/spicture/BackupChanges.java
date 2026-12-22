package io.todu.spicture;

import java.util.*;
import java.util.function.Function;

/** 以媒体地址跟踪改名，以文件名保护同一位置刚恢复或替换的新文件。 */
record BackupChanges(List<Media> uploads, Map<String, BackupIndex.Copy> originals,
        Collection<BackupIndex.Copy> missing, Set<String> live) {
    // 已备份记录只供这一轮使用，移除命中项后剩下的才需要核对删除状态。
    static BackupChanges plan(List<Media> items, Map<String, BackupIndex.Copy> copies,
            Function<Media, String> version) {
        var uploads = new ArrayList<Media>();
        var originals = new HashMap<String, BackupIndex.Copy>();
        var live = new HashSet<String>();
        for (var item : items) {
            if (item.trash) continue;
            live.add(item.name);
            String uri = item.uri.toString();
            var copy = copies.remove(uri);
            if (copy != null && item.name.equals(copy.name()) && item.modified == copy.generation()
                    && item.size == copy.size() && copy.volumeVersion().equals(version.apply(item))
                    && copy.fileModified() == item.fileModified)
                continue;
            uploads.add(item);
            if (copy != null) originals.put(uri, copy);
        }
        return new BackupChanges(uploads, originals, copies.values(), live);
    }
}
