package io.todu.spicture;

import android.content.Context;
import java.io.IOException;
import java.util.*;
import org.json.JSONArray;

/** 单轮备份独占连接。增量任务没有变化时不连接服务器，也不占用相册浏览的通道。 */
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
    private final Set<String> folders = new HashSet<>();
    // 保留原始名称供精确判断，额外记录忽略大小写后的数量，避免缺失目录逐个遍历根目录。
    private final Map<String, Integer> folded = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    private void addFolder(String name) {
        if (folders.add(name)) folded.merge(name, 1, Integer::sum);
    }

    private final Set<String> directories = new HashSet<>();

    Set<String> directories() throws Exception {
        connect();
        return directories;
    }

    // 自动发现使用过滤后的目录名，判断已关联目录是否消失必须使用原始清单。
    boolean containsFolder(String name) throws Exception {
        var connection = connect();
        if (!connection.validFolderName(name) || VaultBackup.FOLDER.equalsIgnoreCase(name)) throw new IOException();
        if (folders.contains(name) && folded.getOrDefault(name, 0) == 1) return true;
        if (folded.containsKey(name)) throw new IOException();
        return false;
    }

    private static final java.util.regex.Pattern INVALID =
            java.util.regex.Pattern.compile("[<>:\"|?*]");

    private void record(List<Server.Entry> entries) {
        directories.clear();
        for (var entry : entries) {
            String name = entry.name();
            if (entry.directory() && !VaultBackup.FOLDER.equalsIgnoreCase(name) && server.validFolderName(name)
                    && !INVALID.matcher(name).find() && !name.endsWith(".") && name.equals(name.trim()))
                directories.add(name);
        }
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
            for (var entry : entries) {
                if (entry.directory()) addFolder(entry.name());
                else folded.merge(entry.name(), 1, Integer::sum);
            }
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
        if (folders.contains(name) || folded.containsKey(name) && !old.equalsIgnoreCase(name))
            throw new java.nio.file.FileAlreadyExistsException(name);
        if (containsFolder(old)) {
            connection.renameFolder(root, root + old + "/", name);
            directories.remove(old);
            directories.add(name);
            folders.remove(old);
            folded.computeIfPresent(old, (key, count) -> count == 1 ? null : count - 1);
            addFolder(name);
        }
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
            addFolder(name);
        }
        return new VaultRemote(connection, root, parts);
    }

    Folder open(String name, boolean allowCreate) throws Exception {
        return open(name, allowCreate, true);
    }

    Folder open(String name, boolean allowCreate, boolean listFiles) throws Exception {
        if (VaultBackup.FOLDER.equalsIgnoreCase(name)) throw new IOException();
        var connection = connect();
        if (!connection.validFolderName(name)) throw new IOException();
        boolean create = !containsFolder(name);
        if (create && !allowCreate) throw new IOException();
        if (create) {
            connection.createFolder(root, name);
            addFolder(name);
            directories.add(name);
        }
        String path = root + name + "/";
        connection.checkDirectory(path, root);
        return new Folder(path, create, listFiles);
    }

    final class Folder {
        private final String path;
        final ServerUpload writer;
        private final boolean complete;
        private final Map<String, Server.Entry> files = new HashMap<>();

        Folder(String path, boolean created, boolean listFiles) throws Exception {
            this.path = path;
            writer = server.uploader(path).forBackup();
            complete = created || listFiles;
            if (!created && listFiles) {
                for (var entry : server.list(path, parts)) {
                    if (files.putIfAbsent(entry.name(), entry) != null) throw new IOException();
                }
            }
        }

        void lookup(String name) throws Exception {
            if (complete || files.containsKey(name)) return;
            var entry = writer.lookup(name);
            if (entry != null) files.put(name, entry);
        }

        // 网络线程只写自己的槽。所有查询结束后由调度线程合并，避免并发修改目录清单。
        void lookupBatch(List<Media> items, NetworkConcurrency.Transfer limits,
                java.util.function.BooleanSupplier stopped) throws Exception {
            if (complete || items.isEmpty()) return;
            int width = yielding() ? 1 : Math.min(items.size(), Math.min(TransferBatch.MAX_FILES, limits.files(sftp())));
            if (limits.batch() == 0 && !(sftp() && limits.sftpUpload() > 0))
                width = Math.min(width, server.metadataWindow.width());
            if (width > 1) width = writer.prepareBatch(width);
            var entries = new Server.Entry[items.size()];
            var batch = new TransferBatch(width, limits, stopped, false,
                    (sum, slot, percent, values) -> {}).queued(items.size()).observe(server, false, true);
            batch.run(items, 0, (i, read, bytes) -> {
                String name = items.get(i).name;
                if (files.containsKey(name)) read.unsampled = true;
                else entries[i] = writer.forSlot(read.worker).lookup(name);
            });
            for (int i = 0; i < entries.length; i++)
                if (entries[i] != null) files.put(items.get(i).name, entries[i]);
        }

        int entryCount() { return files.size(); }

        boolean hasMedia() {
            for (var entry : files.values()) if (media(entry) != null) return true;
            return false;
        }

        Server.Entry moveTo(BackupIndex.Copy old, Folder destination, String name) throws Exception {
            var item = remote(old);
            if (item == null || destination.exists(name)) return null;
            var entry = server.moveFile(item, root, destination.path, name);
            files.remove(old.name());
            destination.files.put(name, entry);
            return entry;
        }

        Server server() { return server; }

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

        void renameCurrent(String old, String name) throws Exception {
            var item = media(files.get(old));
            if (item == null || exists(name)) throw new IOException();
            var entry = server.renameFile(item, root, name);
            files.remove(old);
            files.put(name, entry);
        }

        // 新名称已发布。两端均有独立修改且服务器优先时，不能连带删除原文件。
        void finishRename(BackupIndex.Copy old, boolean serverFirst) throws Exception {
            var prior = files.get(old.name());
            if (prior == null) return;
            if (prior.size() == old.size()) delete(old);
            else if (!serverFirst) deleteCurrent(old.name());
        }

        void deleteCurrent(String name) throws Exception {
            var item = media(files.get(name));
            if (item == null) throw new IOException();
            server.deleteFile(item, root, true, false);
            files.remove(name);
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
