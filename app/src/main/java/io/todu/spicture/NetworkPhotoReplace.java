package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 网络原片只在同一目录内交换文件名。发生断线时保留无法确认状态的备份。 */
final class NetworkPhotoReplace {
    private final Gallery g;
    private final Server server;
    private final String album, root;
    private final Media item;
    private final String id = "SPicture-" + UUID.randomUUID();
    private Media saved;
    private String backup;
    private boolean uncertain;

    NetworkPhotoReplace(Gallery g, Media item) {
        this.g = g;
        this.item = item;
        album = g.album;
        root = g.net.path;
        server = g.net.server;
    }

    boolean current() {
        return server != null && server == g.net.server && album != null && album.equals(g.album)
                && item.scope.equals(g.net.cacheScope(album)) && !item.removed;
    }

    private Media entry(String name, long size, int width, int height, String mime) throws Exception {
        var stat = server.fileEntry(item.path, name, size);
        if (!name.equals(stat.name())) throw new RemoteActions.Changed();
        var media = new Media(null, name, item.path, mime, stat.time(), size, width, height, false, false);
        media.remote = item.path + name;
        media.remoteTag = stat.tag();
        media.scope = item.scope;
        return media;
    }

    // 与编辑器打开的原始字节比对，防止同名同尺寸的其他版本被覆盖。
    private void verify(Media media, File local, BooleanSupplier stopped) throws IOException {
        byte[] a = new byte[65536], b = new byte[a.length];
        try (var file = new DataInputStream(new FileInputStream(local));
                var remote = server.source(media.remote, media.size, stopped)) {
            for (long pos = 0; pos < media.size;) {
                if (stopped.getAsBoolean()) throw new InterruptedIOException();
                int n = remote.readAt(pos, a, 0, (int) Math.min(a.length, media.size - pos));
                if (n <= 0) throw new EOFException();
                file.readFully(b, 0, n);
                if (!Arrays.equals(a, b)) throw new RemoteActions.Changed();
                pos += n;
            }
            if (file.read() != -1) throw new RemoteActions.Changed();
        }
    }

    void write(ReplacementFiles files, BooleanSupplier stopped) throws Exception {
        files.failure = tr(R.string.ui_cannot_verify_server_original);
        server.checkPath(item, root);
        server.discard(item);
        // 先确认原件版本，过期的编辑不上传。正式改名前服务器还会再次检查。
        Media current = entry(item.name, item.size, item.width, item.height, item.mime);
        if (current.time != item.time || !Objects.equals(current.remoteTag, item.remoteTag))
            throw new RemoteActions.Changed();
        long size = files.result.length();
        String name = id + ".part";
        Media temp = new Media(null, name, item.path, files.outputMime, 0, size, files.width, files.height, false, false);
        files.failure = tr(R.string.ui_upload_or_verification_failed);
        synchronized (server) {
            try (var input = new FileInputStream(files.result)) {
                // 先完整校验临时文件，失败时原件仍在原路径。
                server.uploader(item.path).put(temp, input, true, new TransferBytes(size, true, stopped), item.time);
            }
        }
        Media staged = entry(name, size, files.width, files.height, files.outputMime);
        Media verified = staged;
        try {
            files.failure = tr(R.string.ui_server_original_changed_or_rename_failed);
            if (stopped.getAsBoolean()) throw new InterruptedIOException();
            backup = id + ".bak";
            uncertain = true;
            server.renameFile(item, root, backup);
            Media old = entry(backup, item.size, item.width, item.height, item.mime);
            try {
                verify(old, files.original, stopped);
                if (stopped.getAsBoolean()) throw new InterruptedIOException();
                files.failure = tr(R.string.ui_cannot_replace_server_original);
                server.renameFile(staged, root, files.outputName);
                staged = null;
            } catch (Exception failure) {
                // 恢复时禁止覆盖可能已被其他客户端写入的同名文件。
                server.renameFile(old, root, item.name);
                uncertain = false;
                throw failure;
            }
            saved = entry(files.outputName, size, files.width, files.height, files.outputMime);
            files.failure = tr(R.string.ui_new_photo_verification_failed);
            // 同目录改名不改变内容。版本缺失或变化时仍完整核对，成功后才删除备份。
            if (!sameVersion(verified, saved)) verify(saved, files.result, () -> false);
            uncertain = false;
            try {
                server.deleteFile(old, root);
                backup = null;
            } catch (Exception ignored) {
                // 服务器可能只允许移动，保留备份并告知用户。
            }
        } finally {
            if (staged != null) {
                try { server.deleteFile(staged, root); } catch (Exception ignored) {}
            }
        }
        saved.previewRatio = (float) files.height / files.width;
        saved.ratioKnown = true;
        saved.autoCoverAlbum = item.autoCoverAlbum;
        item.removed = true;
        try {
            FolderPreview.changed(g, item, saved);
            var ids = g.net.discardFiles(Set.of(item));
            NetworkCover.removeItems(g, album, item.scope, root, ids);
        } catch (RuntimeException ignored) {
            // 写入已完成，缓存可在下一次扫描中重建。
        }
    }

    private boolean sameVersion(Media staged, Media published) {
        if (staged.size != published.size) return false;
        if (server.dav != null)
            return WebDav.strong(staged.remoteTag) && staged.remoteTag.equals(published.remoteTag);
        return staged.time > 0 && staged.time == published.time;
    }

    String warning() {
        return uncertain ? tr(R.string.ui_check_the_original_and_its_backup) + backup : null;
    }

    void publish() {
        var list = new ArrayList<>(g.albums.getOrDefault(album, List.of()));
        int index = list.indexOf(item);
        if (index >= 0) {
            list.set(index, saved);
            g.albums.put(album, list);
        }
        if (backup != null) g.toast(tr(R.string.ui_server_kept_an_original_backup) + backup);
    }
}
