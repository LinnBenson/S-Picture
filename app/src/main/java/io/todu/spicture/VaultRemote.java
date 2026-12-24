package io.todu.spicture;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 复用备份连接、临时上传和无覆盖发布，只在保留目录中读写加密对象。 */
final class VaultRemote {
    private static final String INFO = "vault.info", DELETED = "deleted";
    private final String root, path;
    final Server server;
    final ServerUpload writer;
    final Map<String, Server.Entry> files = new HashMap<>();
    private Media info;
    private final BackupParts parts;
    private boolean hasDeletes, occupied;

    // 换机输入密码前只取配置。配置缺失时再列目录，避免把损坏的旧备份当作空目录。
    static byte[] inspect(Server server, String root, TransferRead read) throws Exception {
        return new VaultRemote(server, root, true, null).config(read);
    }

    VaultRemote(Server server, String root, BackupParts parts) throws Exception {
        this(server, root, false, parts);
    }

    private VaultRemote(Server server, String root, boolean inspect, BackupParts parts) throws Exception {
        this.parts = parts;
        this.server = server;
        this.root = root;
        path = root + VaultBackup.FOLDER + "/";
        server.checkDirectory(path, root);
        writer = server.uploader(path).forBackup();
        if (inspect) {
            try {
                info = remote(server.fileEntry(path, INFO, VaultKeys.CONFIG_SIZE));
                return;
            } catch (Exception unavailable) {
                // 只有成功列出空目录才允许创建新配置。
            }
        }
        for (var entry : server.list(path, parts)) {
            occupied = true;
            String name = entry.name();
            if (entry.directory()) {
                if (DELETED.equals(name)) hasDeletes = true;
            } else if (INFO.equals(name)) info = remote(entry);
            else if (name.endsWith(".spv") && VaultStore.validId(name.substring(0, name.length() - 4)))
                files.put(name.substring(0, 36), entry);
        }
    }

    Media file(String name, long size) {
        return new Media(null, name, path, "application/octet-stream", 0, size, 0, 0, false, false);
    }

    Media remote(Server.Entry entry) {
        return remote(path, entry);
    }

    static Media remote(String path, Server.Entry entry) {
        var item = new Media(null, entry.name(), path, "application/octet-stream", entry.time(),
                entry.size(), 0, 0, false, false);
        item.remote = path + item.name;
        item.remoteTag = entry.tag();
        return item;
    }

    byte[] config(TransferRead read) throws Exception {
        if (info == null) {
            if (occupied) throw new IOException("缺少加密备份配置");
            return null;
        }
        if (info.size != VaultKeys.CONFIG_SIZE) throw new IOException();
        byte[] contents = new byte[VaultKeys.CONFIG_SIZE];
        try (var input = new DataInputStream(read.open(server, info))) {
            input.readFully(contents);
            if (input.read() != -1) throw new IOException();
        }
        return contents;
    }

    void create(byte[] config, BooleanSupplier stopped) throws Exception {
        if (occupied) throw new IOException();
        writer.putEncrypted(file(INFO, config.length), new ByteArrayInputStream(config),
                new TransferBytes(config.length, false, stopped));
    }

    Set<String> deletions(VaultKeys keys, File queue, BackupTransfers transfers) throws Exception {
        File[] pending = queue.listFiles();
        if (pending == null && queue.exists()) throw new IOException();
        if (!hasDeletes && (pending == null || pending.length == 0)) return Collections.emptySet();
        if (!hasDeletes) server.createFolder(path, DELETED);
        String folder = path + DELETED + "/";
        server.checkDirectory(folder, root);
        // 目录可能刚由另一台设备创建，始终以服务器实际列表为准。
        var entries = server.list(folder, parts);
        return new VaultDeletions(server, root, folder, keys, transfers).sync(entries, pending);
    }

    void remove(Media item) throws Exception {
        server.deleteFile(item, root, true, false);
    }
}
