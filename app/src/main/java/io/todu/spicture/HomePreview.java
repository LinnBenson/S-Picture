package io.todu.spicture;

import android.net.Uri;
import java.io.*;
import java.util.*;

/** 首页只缓存最近一屏的媒体信息，不保存像素，也不参与媒体库的增量水位计算。 */
final class HomePreview {
    private static final int LIMIT = 96;
    private final Gallery gallery;
    private final File file;
    private volatile Map<String, LibrarySnapshot.Stamp> saved;
    private volatile long revision;

    HomePreview(Gallery gallery) {
        this.gallery = gallery;
        file = new File(gallery.getCacheDir(), "dir-index-home.sealed");
    }

    // 使用本轮查询已经取得的卷版本，避免为首屏再查询一次媒体库。
    List<Media> read(Map<String, LibrarySnapshot.Stamp> stamps, Set<String> locked) {
        if (stamps.isEmpty() || !file.isFile()) return List.of();
        long ticket = CacheCleanup.revision();
        try (var in = new DataInputStream(new BufferedInputStream(CacheCipher.input(file)))) {
            int volumes = in.readInt();
            if (volumes != stamps.size()) return List.of();
            for (int i = 0; i < volumes; i++) {
                var stamp = stamps.get(in.readUTF());
                if (stamp == null || !in.readUTF().equals(stamp.version())
                        || in.readLong() != stamp.generation()) return List.of();
            }
            int count = in.readInt();
            if (count < 1 || count > LIMIT) return List.of();
            var items = new ArrayList<Media>(count);
            for (int i = 0; i < count; i++) {
                var item = new Media(Uri.parse(in.readUTF()), in.readUTF(), in.readUTF(), in.readUTF(),
                        in.readLong(), in.readLong(), in.readInt(), in.readInt(), in.readBoolean(), false);
                item.modified = in.readLong();
                item.duration = in.readLong();
                item.hasCaptureTime = in.readBoolean();
                if (!locked.contains(item.path) && !gallery.hidden(item.path)) items.add(item);
            }
            if (in.read() != -1 || !CacheCleanup.current(ticket)) return List.of();
            if (items.size() == count) {
                saved = stamps;
                revision = ticket;
            }
            return items;
        } catch (IOException | RuntimeException unavailable) {
            return List.of();
        }
    }

    // 只在首页拿到完整结果后保存。滚动、重新进入和媒体库无变化时不写盘。
    void save(LibrarySnapshot library, List<Media> visible) {
        var stamps = library.volumes();
        long ticket = CacheCleanup.revision();
        if (stamps.isEmpty() || visible.isEmpty() || (ticket == revision && stamps.equals(saved))) return;
        var first = List.copyOf(visible.subList(0, Math.min(visible.size(), LIMIT)));
        saved = stamps;
        revision = ticket;
        gallery.io.execute(() -> write(stamps, first, ticket));
    }

    private synchronized void write(Map<String, LibrarySnapshot.Stamp> stamps, List<Media> first, long ticket) {
        if (saved != stamps || !CacheCleanup.current(ticket)) return;
        File temp = null;
        try {
            temp = CacheParts.create("dir-index-home-", "", gallery.getCacheDir());
            try (var out = new DataOutputStream(new BufferedOutputStream(CacheCipher.output(temp, file)))) {
                out.writeInt(stamps.size());
                for (var pair : stamps.entrySet()) {
                    out.writeUTF(pair.getKey());
                    out.writeUTF(pair.getValue().version());
                    out.writeLong(pair.getValue().generation());
                }
                out.writeInt(first.size());
                for (Media item : first) {
                    if (item.removed || item.trash || item.remote != null || item.privatePreview()) return;
                    out.writeUTF(item.uri.toString());
                    out.writeUTF(item.name);
                    out.writeUTF(item.path);
                    out.writeUTF(item.mime);
                    out.writeLong(item.time);
                    out.writeLong(item.size);
                    out.writeInt(item.width);
                    out.writeInt(item.height);
                    out.writeBoolean(item.favorite);
                    out.writeLong(item.modified);
                    out.writeLong(item.duration);
                    out.writeBoolean(item.hasCaptureTime);
                }
            }
            CacheCleanup.publish(ticket, temp, file);
        } catch (IOException | RuntimeException ignored) {
            // 缓存不可写时仍使用完整媒体库。
        } finally {
            CacheParts.finish(temp);
        }
    }
}
