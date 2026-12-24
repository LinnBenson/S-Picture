package io.todu.spicture;

import android.content.Context;
import java.io.IOException;
import java.util.*;
import org.json.JSONArray;

/** 单轮备份独占连接。没有变化时不连接服务器，也不占用相册浏览的通道。 */
final class BackupTarget implements AutoCloseable {
    private final Context context;
    final String key, data, root;
    private Server server;
    private BackupParts parts;

    void enableCleanup() {
        parts = new BackupParts(root, run);
    }
    private final BackupRun run;
    static final class LoginRequired extends IOException {}
    private Exception connectionFailure;

    Exception connectionFailure() { return connectionFailure; }

    boolean connected() { return server != null; }
    private final Set<String> written = new HashSet<>();
    private final Set<String> folders = new HashSet<>();

    private final Map<String, Long> times = new HashMap<>();

    Map<String, Long> directories() throws Exception {
        connect();
        return times;
    }

    private static final java.util.regex.Pattern INVALID =
            java.util.regex.Pattern.compile("[<>:\"|?*]");

    private void record(List<Server.Entry> entries) {
        times.clear();
        for (var entry : entries) {
            String name = entry.name();
            if (entry.directory() && !VaultBackup.FOLDER.equalsIgnoreCase(name) && server.validFolderName(name)
                    && !INVALID.matcher(name).find() && !name.endsWith(".") && name.equals(name.trim()))
                times.put(name, entry.time());
        }
    }

    void refreshTimes() throws Exception {
        if (written.isEmpty()) return;
        // 只更新本轮写过的目录，其他目录在传输期间发生的变化留到下次检查。
        for (var entry : server.list(root))
            if (entry.directory() && written.contains(entry.name())) times.put(entry.name(), entry.time());
    }

    BackupTarget(Context context, String key) throws Exception {
        this(context, key, null);
    }

    BackupTarget(Context context, String key, BackupRun run) throws Exception {
        this.run = run;
        this.context = context;
        this.key = key;
        data = Backup.prefs(context).getString(key, "");
        root = new JSONArray(data).getString(3);
    }

    private Server connect() throws Exception {
        if (run != null && run.getAsBoolean()) throw new java.io.InterruptedIOException();
        if (server != null) return server;
        // 同一轮所有相册共用目标。地址全部失败后交给系统退避，避免逐相册重复等待连接超时。
        if (connectionFailure != null) throw connectionFailure;
        try {
            return openConnection();
        } catch (Exception failure) {
            connectionFailure = failure;
            throw failure;
        }
    }

    private Server openConnection() throws Exception {
        var config = new JSONArray(data);
        var login = NetworkLogin.read(Backup.prefs(context), key, data);
        if (login == null) throw new LoginRequired();
        var candidate = new Server(AddressList.read(config), config.optBoolean(5, false), key);
        try {
            if (run != null) {
                run.server = candidate;
                if (run.getAsBoolean()) throw new java.io.InterruptedIOException();
            }
            var entries = candidate.openBackup(context, config.getBoolean(0), config.getString(2), login, root);
            for (var entry : entries) if (entry.directory()) folders.add(entry.name());
            server = candidate;
            record(entries);
            return server;
        } catch (Exception failure) {
            candidate.close();
            throw failure;
        }
    }

    // 目录改名只作用于已关联的原目录，碰到现有目录时不挪走其他设备的文件。
    void rename(String old, String name) throws Exception {
        if (VaultBackup.FOLDER.equalsIgnoreCase(old) || VaultBackup.FOLDER.equalsIgnoreCase(name))
            throw new IOException();
        var connection = connect();
        if (!connection.validFolderName(name)) throw new IOException();
        if (folders.contains(old)) {
            connection.renameFolder(root, root + old + "/", name);
            written.add(name);
            folders.remove(old);
            folders.add(name);
        }
    }

    void markWritten(String name) {
        written.add(name);
    }

    Folder open(String name) throws Exception {
        return open(name, true);
    }

    byte[] vaultConfig(TransferRead read) throws Exception {
        var connection = connect();
        if (!folders.contains(VaultBackup.FOLDER)) return null;
        return VaultRemote.inspect(connection, root, read);
    }

    VaultRemote vault() throws Exception {
        var connection = connect();
        String name = VaultBackup.FOLDER;
        if (!folders.contains(name)) {
            connection.createFolder(root, name);
            folders.add(name);
        }
        return new VaultRemote(connection, root, parts);
    }

    Folder open(String name, boolean allowCreate) throws Exception {
        if (VaultBackup.FOLDER.equalsIgnoreCase(name)) throw new IOException();
        var connection = connect();
        if (!connection.validFolderName(name)) throw new IOException();
        boolean create = !folders.contains(name);
        if (create && !allowCreate) throw new IOException();
        if (create) {
            connection.createFolder(root, name);
            written.add(name);
            folders.add(name);
        }
        String path = root + name + "/";
        connection.checkDirectory(path, root);
        return new Folder(path, create);
    }

    final class Folder {
        private final String path;
        final ServerUpload writer;
        private final Map<String, Server.Entry> files = new HashMap<>();

        Folder(String path, boolean created) throws Exception {
            this.path = path;
            writer = server.uploader(path).forBackup();
            if (!created) for (var entry : server.list(path, parts)) files.put(entry.name(), entry);
        }

        boolean yielding() { return server.yieldBandwidth(); }

        boolean sftp() { return server.sftp(); }

        boolean exists(String name) { return files.containsKey(name); }

        boolean hasFile(Media item) {
            var entry = files.get(item.name);
            return entry != null && !entry.directory();
        }

        List<Media> released(Set<String> names) {
            var result = new ArrayList<Media>();
            for (String name : names) addMedia(result, files.get(name));
            return result;
        }

        List<Media> remoteOnly(Set<String> local) {
            var result = new ArrayList<Media>();
            for (var entry : files.values())
                if (!local.contains(entry.name())) addMedia(result, entry);
            return result;
        }

        private void addMedia(List<Media> result, Server.Entry entry) {
            var item = media(entry);
            if (item != null) result.add(item);
        }

        Media media(Server.Entry entry) {
            if (entry == null || entry.directory() || !server.validFolderName(entry.name())) return null;
            return DirectoryScan.media("", path, entry);
        }

        android.net.Uri replace(Media remote, Media local, String album, TransferBytes bytes,
                TransferRead read, android.net.Uri directory) throws Exception {
            return BackupReplacement.replace(context, remote, local, album, bytes, directory,
                    () -> read.open(server, remote));
        }

        android.net.Uri download(Media item, String album, String volume, TransferBytes bytes,
                TransferRead read, android.net.Uri directory) throws Exception {
            try (var input = read.open(server, item)) {
                return MediaDestination.save(context, item, album, volume, input, bytes, directory);
            }
        }

        Server.Entry upload(Media item, TransferBytes bytes, int slot) throws Exception {
            var prior = files.get(item.name);
            if (!server.validFolderName(item.name) || prior != null && (prior.directory() || prior.size() < 0))
                throw new IOException();
            try (var input = context.getContentResolver().openInputStream(item.uri)) {
                return writer.forSlot(slot).putBackup(item, input, bytes, prior != null);
            }
        }

        Server.Entry entry(String name) {
            return files.get(name);
        }

        java.io.InputStream openRead(BackupIndex.Copy copy, TransferRead read) throws Exception {
            return read.open(server, remote(copy));
        }

        private Media remote(BackupIndex.Copy copy) throws IOException {
            var entry = files.get(copy.name());
            if (entry == null) return null;
            if (entry.directory() || entry.size() != copy.size()) throw new IOException();
            var item = DirectoryScan.media("", path, entry);
            if (item == null) throw new IOException();
            return item;
        }

        Server.Entry rename(BackupIndex.Copy old, Media item) throws Exception {
            if (exists(item.name)) return null;
            Media remote = remote(old);
            if (remote == null) return null;
            var entry = server.renameFile(remote, root, item.name);
            files.remove(old.name());
            return entry;
        }

        void delete(BackupIndex.Copy copy) throws Exception {
            Media remote = remote(copy);
            if (remote == null) return;
            server.deleteFile(remote, root, true, false);
            files.remove(copy.name());
        }
    }

    @Override public void close() {
        if (server != null) server.close();
    }
}
