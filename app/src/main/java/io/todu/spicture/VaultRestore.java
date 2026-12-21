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

    VaultRestore(Gallery g, BooleanSupplier stopped) {
        this.g = g;
        this.stopped = stopped;
        for (var album : SavedConnection.destinations(g)) albums.put(album.key(), album);
    }

    // 封面和显示名称不影响原连接的身份。登录密码不写进加密相册。
    static String identity(String data) throws Exception {
        var config = new org.json.JSONArray(data);
        config.put(4, "");
        return ThumbnailStore.hash(config.toString());
    }

    SavedConnection match(Media item) {
        var source = item.vault;
        var album = albums.get(source.album());
        if (album == null) return null;
        try {
            if (!identity(album.data()).equals(source.source())) return null;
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
        server = new Server(album.endpoint(), album.literal());
        g.net.uploadServer = server;
        try {
            server.connect(g, album.ssh(), album.user(), secret);
            connected = album.key();
            return server;
        } catch (Exception error) {
            unavailable.add(album.key());
            closeServer();
            throw error;
        }
    }

    // 返回是否使用了本机备用目录。写入和回读校验都通过后才允许移除加密原件。
    boolean write(Media item, java.util.function.Supplier<TransferBytes> transfer) throws Exception {
        VaultStore.Entry entry = item.vault;
        try (var input = entry.input()) {
            if (stopped.getAsBoolean()) throw new InterruptedIOException();
            if (entry.album().isEmpty()) {
                if (!MediaStore.getExternalVolumeNames(g).contains(entry.volume())
                        || !entry.path().contains("/")) throw new IOException();
                new Actions(g, item).copy(entry.path(), input, transfer.get(), true, entry.volume());
            } else {
                var album = match(item);
                Server target = connect(album);
                if (stopped.getAsBoolean()) throw new InterruptedIOException();
                target.uploader(entry.path()).put(item, input, true, transfer.get());
                DirectoryIndex.remove(g, g.net.cacheScope(album.key()));
            }
            return false;
        } catch (Exception unavailable) {
            if (stopped.getAsBoolean()) throw new InterruptedIOException();
            try (var input = entry.input()) {
                new Actions(g, item).copy(VaultStore.FALLBACK, input, transfer.get(), true,
                        MediaStore.VOLUME_EXTERNAL_PRIMARY);
            }
            return true;
        }
    }

    void abort() {
        var active = server;
        if (active != null) active.abortTransfer();
    }

    private void closeServer() {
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
