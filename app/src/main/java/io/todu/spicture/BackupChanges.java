package io.todu.spicture;

import java.util.*;
import java.util.function.Function;

/** 只按名称和大小挑选待传文件。媒体地址用于识别本地改名，不用于推断服务器改名。 */
record BackupChanges(List<Media> uploads, Map<String, BackupIndex.Copy> originals,
        Collection<BackupIndex.Copy> missing, Set<String> live) {
    static BackupChanges plan(List<Media> items, Map<String, BackupIndex.Copy> copies,
            Function<Media, String> version, boolean merge) {
        var uploads = new ArrayList<Media>();
        var originals = new HashMap<String, BackupIndex.Copy>();
        var live = new HashSet<String>();
        for (var item : items) if (!item.trash) live.add(item.name);
        for (var item : items) {
            if (item.trash) continue;
            String uri = item.uri.toString();
            var old = copies.get(uri);
            if (old != null && !old.name().equals(item.name)
                    && (!old.volumeVersion().equals(version.apply(item)) || live.contains(old.name()))) old = null;
            if (old != null) {
                copies.remove(uri);
                if (!merge && item.name.equals(old.name()) && item.size == old.size()
                        && old.volumeVersion().equals(version.apply(item))) continue;
                originals.put(uri, old);
            }
            uploads.add(item);
        }
        return new BackupChanges(uploads, originals, copies.values(), live);
    }
}
