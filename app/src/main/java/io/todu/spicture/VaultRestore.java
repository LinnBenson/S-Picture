package io.todu.spicture;

import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 只向原连接、原账号和原目录还原。网络不可用时重新打开密文，从头写入本机。 */
final class VaultRestore implements AutoCloseable {
    private final Gallery g;
    private final BooleanSupplier stopped;
    private final Map<String, SavedConnection> albums = new HashMap<>();
    private final Set<String> unavailable = new HashSet<>();
    private final Map<String, NetworkLogin> logins = new HashMap<>();
    private String connected;
    private volatile Server server;
    private ServerUpload writer;

    Server server() { return server; }
    private String directory;
    private final NetworkConcurrency.Transfer limits;

    VaultRestore(Gallery g, BooleanSupplier stopped, NetworkConcurrency.Transfer limits) {
        this.limits = limits;
        this.g = g;
        this.stopped = stopped;
        for (var album : SavedConnection.destinations(g)) albums.put(album.key(), album);
    }

    SavedConnection match(Media item) {
        var source = item.vault;
        var album = albums.get(source.album());
        if (album == null) return null;
        try {
            if (!AlbumSource.vault(g, album.key(), album.data()).equals(source.source())) return null;
            String root = new org.json.JSONArray(album.data()).getString(3);
            return source.path().startsWith(root) ? album : null;
        } catch (Exception invalid) {
            return null;
        }
    }

    void login(String key, NetworkLogin secret) {
        if (secret == null) unavailable.add(key);
        else logins.put(key, secret);
    }

    private Server connect(SavedConnection album) throws Exception {
        if (album == null || unavailable.contains(album.key())) throw new IOException();
        if (album.key().equals(connected)) return server;
        closeServer();
        NetworkLogin secret = logins.get(album.key());
        if (secret == null) secret = album.login(g);
        if (secret == null) throw new IOException();
        server = new Server(album.endpoints(), album.literal(), album.key());
        g.net.uploadServer = server;
        try {
            server.connect(g, album.ssh(), album.user(), secret, new org.json.JSONArray(album.data()).getString(3));
            connected = album.key();
            return server;
        } catch (Exception error) {
            unavailable.add(album.key());
            closeServer();
            throw error;
        }
    }

    // 只在组间切换连接。相同账号、相册绑定和目录的相邻文件共用一组写入通道。
    int prepare(List<Media> items, int first) throws InterruptedIOException {
        var entry = items.get(first).vault;
        try {
            Server target = connect(match(items.get(first)));
            if (stopped.getAsBoolean()) throw new InterruptedIOException();
            if (!entry.path().equals(directory)) {
                if (writer != null) writer.closeExtras();
                writer = target.uploader(entry.path());
                directory = entry.path();
            }
            int width = Math.min(TransferBatch.width(items, first), limits.files(target, true, items.get(first).size));
            for (int slot = 1; slot < width; slot++) {
                var next = items.get(first + slot).vault;
                if (!entry.album().equals(next.album()) || !entry.source().equals(next.source())
                        || !entry.path().equals(next.path())) {
                    width = slot;
                    break;
                }
            }
            return width == 1 ? 1 : writer.prepareBatch(width);
        } catch (Exception unavailable) {
            if (stopped.getAsBoolean()) throw new InterruptedIOException();
            // 不能把上一次连接或目录当作本次目标。
            clearWriter();
            return 1;
        }
    }

    // 网络故障时重新打开密文并重建摘要，备用副本也必须通过回读校验。
    boolean write(Media item, int slot, int width, TransferRead read, TransferBytes bytes) throws Exception {
        VaultStore.Entry entry = item.vault;
        try (var input = entry.input()) {
            bytes.check();
            if (entry.album().isEmpty()) {
                if (!MediaStore.getExternalVolumeNames(g).contains(entry.volume())
                        || !entry.path().contains("/")) throw new IOException();
                new Actions(g, item).copy(entry.path(), input, bytes, true, entry.volume());
            } else {
                if (writer == null) throw new IOException();
                // 解密流按顺序认证，上传检查长度和发布结果，不再下载临时文件。
                if (writer.smbTarget()) bytes.smbUpload(width, limits.smbUpload());
                if (bytes.uploadLanes() < 2 && item.size >= TransferPipe.PARALLEL_MIN)
                    bytes.network(writer.smbTarget(), false, read::abort);
                writer.forSlot(slot).put(item, input, false, bytes, entry.modified());
                DirectoryIndex.remove(g, g.net.cacheScope(entry.album()));
            }
            return false;
        } catch (Exception unavailable) {
            bytes.check();
            try (var input = entry.input()) {
                new Actions(g, item).copy(VaultStore.FALLBACK, input, bytes.restart(), true,
                        MediaStore.VOLUME_EXTERNAL_PRIMARY);
            }
            return true;
        }
    }

    private void clearWriter() {
        if (writer != null) writer.closeExtras();
        writer = null;
        directory = null;
    }

    void abort() {
        var active = server;
        if (active != null) active.abortTransfer();
    }

    private void closeServer() {
        clearWriter();
        if (server == null) return;
        if (g.net.uploadServer == server) g.net.uploadServer = null;
        server.close();
        server = null;
        connected = null;
    }

    @Override public void close() {
        closeServer();
        logins.clear();
    }
}
