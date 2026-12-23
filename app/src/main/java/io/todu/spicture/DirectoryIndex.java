package io.todu.spicture;

import java.io.*;
import java.util.*;

/** 每个网络相册仅保留一份完整索引，扫描范围变化、取消或读取失败时不混用。 */
final class DirectoryIndex {
    private static final long DAY = 86400000L;

    static boolean expired(File file, long now) {
        return file.lastModified() < now - 30 * DAY;
    }

    record Snapshot(List<Media> items, List<AlbumFolders.Child> folders) {}

    private static File file(Gallery g, String scope) {
        return new File(g.getCacheDir(), "dir-index-" + scope + ".sealed");
    }

    static void remove(Gallery g, String scope) {
        synchronized (CacheCleanup.class) {
            file(g, scope).delete();
        }
    }

    // 旧索引可能包含加密备份目录或其子目录。只检查相册根目录以下的完整路径段。
    private static boolean containsVault(String path, int start) {
        int length = VaultBackup.FOLDER.length();
        for (int end; (end = path.indexOf('/', start)) >= 0; start = end + 1) {
            if (end - start == length && path.regionMatches(true, start, VaultBackup.FOLDER, 0, length))
                return true;
        }
        return false;
    }

    // 只在当前连接已成功列出根目录之后读取，不用没有通过验证的连接展示旧内容。
    static Snapshot read(Gallery g, DirectoryScan scan) {
        File file = file(g, scan.scope);
        if (scan.depth == 0 || !file.isFile()) return null;
        long now = System.currentTimeMillis();
        if (expired(file, now)) return null;
        try (var in = new DataInputStream(new BufferedInputStream(CacheCipher.input(file)))) {
            if (in.readInt() != scan.depth) return null;
            var items = new ArrayList<Media>();
            int count = in.readInt();
            String path = "";
            for (int i = 0; i < count; i++) {
                if (in.readBoolean()) {
                    path = in.readUTF();
                    if (containsVault(path, scan.root.length())) return null;
                }
                String name = in.readUTF();
                var item = new Media(null, name, path, in.readUTF(), in.readLong(), in.readLong(),
                        0, 0, false, false);
                item.remote = path + name;
                item.scope = scan.scope;
                if (in.readBoolean()) {
                    String tag = in.readUTF();
                    // SFTP 没有 ETag，复用索引的可选版本字段保存已识别的内容变化。
                    if (scan.server.sftp()) {
                        item.sftpHeader = java.util.Base64.getDecoder().decode(tag);
                        if (item.sftpHeader.length != 32) return null;
                        item.modified = java.nio.ByteBuffer.wrap(item.sftpHeader).getLong();
                    } else item.remoteTag = tag;
                }
                item.previewRatio = in.readFloat();
                items.add(item);
            }
            var folders = new ArrayList<AlbumFolders.Child>();
            int size = in.readInt();
            for (int i = 0; i < size; i++) {
                String directory = in.readUTF();
                if (containsVault(directory, scan.root.length())) return null;
                folders.add(new AlbumFolders.Child(directory, in.readUTF(), in.readLong()));
            }
            if (in.read() != -1) return null;
            // 只在索引完整解密、读取成功后续期。
            if (file.lastModified() < now - DAY) file.setLastModified(now);
            AlbumOrder.sortFolders(folders);
            return new Snapshot(items, folders);
        } catch (IOException | RuntimeException ignored) {
            // 缓存不可用时直接从当前目录继续扫描。
        }
        return null;
    }

    static void save(Gallery g, DirectoryScan scan, Snapshot snapshot) {
        if (scan.depth == 0 || scan.incomplete || scan.token != g.net.generation) return;
        File dest = file(g, scan.scope);
        File temp = null;
        try {
            temp = CacheParts.create("dir-index-", "", g.getCacheDir());
            try (var out = new DataOutputStream(new BufferedOutputStream(CacheCipher.output(temp, dest)))) {
                out.writeInt(scan.depth);
                out.writeInt(snapshot.items.size());
                String path = "";
                for (var item : snapshot.items) {
                    if (scan.token != g.net.generation || Thread.currentThread().isInterrupted()) return;
                    boolean changed = !item.path.equals(path);
                    out.writeBoolean(changed);
                    if (changed) out.writeUTF(path = item.path);
                    out.writeUTF(item.name);
                    out.writeUTF(item.mime);
                    out.writeLong(item.time);
                    out.writeLong(item.size);
                    String tag = item.remoteTag;
                    if (item.sftpHeader != null && item.modified != 0 && scan.server.sftp())
                        tag = java.util.Base64.getEncoder().encodeToString(item.sftpHeader);
                    out.writeBoolean(tag != null);
                    if (tag != null) out.writeUTF(tag);
                    out.writeFloat(item.previewRatio);
                }
                out.writeInt(snapshot.folders.size());
                for (var child : snapshot.folders) {
                    out.writeUTF(child.path());
                    out.writeUTF(child.name());
                    out.writeLong(child.time());
                }
            }
            synchronized (CacheCleanup.class) {
                if (scan.token == g.net.generation && scan.data.equals(g.prefs.getString(scan.key, null)))
                    CacheCleanup.publish(scan.ticket, temp, dest);
            }
        } catch (IOException ignored) {
            // 写入失败时保留上一次完整索引。
        } finally {
            CacheParts.finish(temp);
        }
    }
}
