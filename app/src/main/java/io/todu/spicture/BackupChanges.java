package io.todu.spicture;

import java.util.*;
import java.util.function.Function;

/** 以媒体地址跟踪改名，以文件名保护同一位置刚恢复或替换的新文件。 */
record BackupChanges(List<Media> uploads, Map<String, BackupIndex.Copy> originals,
        Collection<BackupIndex.Copy> missing, Set<String> live) {
    // 已备份记录只供这一轮使用，移除命中项后剩下的才需要核对删除状态。
    static BackupChanges plan(List<Media> items, Map<String, BackupIndex.Copy> copies,
            Function<Media, String> version, BackupTarget.Folder folder) {
        return plan(items, copies, version, folder, false);
    }

    static BackupChanges plan(List<Media> items, Map<String, BackupIndex.Copy> copies,
            Function<Media, String> version, BackupTarget.Folder folder, boolean checkMissing) {
        var uploads = new ArrayList<Media>();
        var originals = new HashMap<String, BackupIndex.Copy>();
        var live = new HashSet<String>();
        for (var item : items) {
            if (item.trash) continue;
            live.add(item.name);
            String uri = item.uri.toString();
            var copy = copies.remove(uri);
            // 在同一轮遍历里核对服务器版本和本机变化，主动检查还要补传服务器缺项。
            var entry = folder == null || copy == null ? null : folder.entry(item.name);
            if (checkMissing && (entry == null || entry.directory() || entry.size() != item.size)) copy = null;
            if (copy != null && item.name.equals(copy.name()) && item.modified == copy.generation()
                    && item.size == copy.size() && copy.volumeVersion().equals(version.apply(item))
                    && copy.fileModified() == item.fileModified
                    && !copy.needsCheck(entry))
                continue;
            uploads.add(item);
            if (copy != null) originals.put(uri, copy);
        }
        return new BackupChanges(uploads, originals, copies.values(), live);
    }
}
