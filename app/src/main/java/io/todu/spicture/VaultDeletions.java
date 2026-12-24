package io.todu.spicture;

import java.io.*;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.*;

/** 删除记录只增不减。合并时发布新文件，绝不原地改写另一台设备正在读取的索引。 */
final class VaultDeletions {
    private static final int THRESHOLD = 100;
    // 每片明文最多 512 KiB，避免历史记录增长后分配过大的连续内存。
    private static final int CAPACITY = 32768;
    private final Server server;
    private final String root, folder;
    private final VaultKeys keys;
    private final BackupTransfers transfers;
    private final ServerUpload writer;
    private final Set<String> ids = new HashSet<>();
    private final List<Server.Entry> sources = new ArrayList<>();
    private final List<Server.Entry> redundant = new ArrayList<>();
    private int singles, indexes;
    private boolean overlap;

    VaultDeletions(Server server, String root, String folder, VaultKeys keys, BackupTransfers transfers) throws IOException {
        this.server = server;
        this.root = root;
        this.folder = folder;
        this.keys = keys;
        this.transfers = transfers;
        writer = server.uploader(folder).forBackup();
    }

    private void check() throws InterruptedIOException {
        if (transfers.stopped.getAsBoolean()) throw new InterruptedIOException();
    }

    Set<String> sync(List<Server.Entry> entries, File[] pending) throws Exception {
        boolean fragmented = collect(entries);
        var fresh = new ArrayList<String>();
        if (pending != null) for (File marker : pending) {
            check();
            String id = marker.getName();
            if (!VaultStore.validId(id) || !marker.isDirectory()) continue;
            VaultBackup.discard(marker);
            if (ids.add(id)) fresh.add(id);
        }
        // 并发合并或上次中途退出可能留下多份索引，按实际需要的分片数收敛。
        if (singles + fresh.size() >= THRESHOLD || fragmented) {
            compact();
        } else {
            for (String id : fresh) publish(keys.deletion(id), new byte[]{1}, false);
        }
        cleanup(redundant);
        // 只有全部新记录都已发布才确认本机队列。失败重试时按 UUID 去重。
        if (pending != null) for (File marker : pending) {
            if (ids.contains(marker.getName()) && marker.isDirectory()
                    && !marker.delete() && marker.exists()) throw new IOException();
        }
        return ids;
    }

    // 同一文件可能在分页列目录时重复出现。按文件名去重并固定保留顺序，
    // 避免两台设备各自把对方选中的副本当成冗余文件删除。
    private boolean collect(List<Server.Entry> entries) throws Exception {
        var batches = new TreeMap<String, Server.Entry>();
        var markers = new TreeMap<String, Server.Entry>();
        for (var entry : entries) {
            String name = entry.name();
            if (entry.directory() || !name.endsWith(".del")) continue;
            if (name.length() == 90) markers.put(name, entry);
            else if (name.startsWith("spidx1-")) batches.put(name, entry);
        }
        for (var entry : batches.values()) {
            check();
            collectIndex(entry);
        }
        boolean fragmented = overlap || indexes > (ids.size() + CAPACITY - 1) / CAPACITY;
        var loose = new HashSet<String>();
        for (var entry : markers.values()) {
            check();
            collectSingle(entry, loose);
        }
        return fragmented;
    }

    private void collectSingle(Server.Entry entry, Set<String> loose) throws Exception {
        String id;
        try {
            id = keys.deletedId(entry.name());
        } catch (GeneralSecurityException | IllegalArgumentException unknown) {
            return;
        }
        // 文件名已经包含完整指令。大小异常时仍遵守删除指令，但不删除未知内容。
        if (entry.size() < 0) entry = server.fileEntry(folder, entry.name(), 1);
        if (entry.size() != 1) {
            ids.add(id);
            return;
        }
        if (ids.add(id)) {
            sources.add(entry);
            loose.add(id);
        } else {
            redundant.add(entry);
        }
        if (loose.contains(id)) singles++;
    }

    private void collectIndex(Server.Entry entry) throws Exception {
        int count;
        try {
            count = keys.indexCount(entry.name());
        } catch (GeneralSecurityException | IllegalArgumentException unknown) {
            // 仅凭扩展名不能认定为本相册的删除记录。
            return;
        }
        if (count == 0) return;
        int before = ids.size();
        // 已认证的索引读不全时必须停止，不能把缺失的删除信息当作空集合。
        if (count < 1 || count > CAPACITY) throw new IOException();
        if (entry.size() < 0) entry = server.fileEntry(folder, entry.name(), count * 16L + 28);
        var data = ByteBuffer.wrap(read(entry, count));
        for (int i = 0; i < count; i++) {
            ids.add(new UUID(data.getLong(), data.getLong()).toString());
        }
        if (ids.size() == before) {
            redundant.add(entry);
            return;
        }
        if (ids.size() - before < count) overlap = true;
        indexes++;
        sources.add(entry);
    }

    private byte[] read(Server.Entry entry, int count) throws Exception {
        int size = count * 16 + 28;
        if (entry.size() != size) throw new IOException();
        byte[] bytes = new byte[size];
        var reader = new TransferRead(transfers.stopped, 1, transfers.limits);
        try (var input = new DataInputStream(reader.open(server, VaultRemote.remote(folder, entry)))) {
            input.readFully(bytes);
            if (input.read() != -1) throw new IOException();
        }
        return keys.deletionIndex(false, entry.name(), bytes);
    }

    private void publish(String name, byte[] bytes, boolean verify) throws Exception {
        check();
        var item = new Media(null, name, folder, "application/octet-stream", 0, bytes.length,
                0, 0, false, false);
        // 索引在临时路径读回核对完整密文，校验通过后才允许改名。单条指令由文件名认证。
        writer.put(item, new ByteArrayInputStream(bytes), verify,
                new TransferBytes(bytes.length, verify, transfers.stopped));
    }

    private void compact() throws Exception {
        var iterator = ids.iterator();
        for (int left = ids.size(); left > 0; left -= CAPACITY) {
            check();
            int count = Math.min(left, CAPACITY);
            var data = ByteBuffer.allocate(count * 16);
            for (int i = 0; i < count; i++) {
                var id = UUID.fromString(iterator.next());
                data.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
            }
            String name = keys.indexName(count);
            byte[] encrypted = keys.deletionIndex(true, name, data.array());
            publish(name, encrypted, true);
            // 再按正式名称解密核对，全部分片可读后才移除旧记录。
            var entry = server.fileEntry(folder, name, encrypted.length);
            if (!Arrays.equals(data.array(), read(entry, count))) throw new IOException();
        }
        // 所有分片读回一致后，只删除快照中已认证且版本未变的文件，保留并发新增记录。
        cleanup(sources);
    }

    private void cleanup(List<Server.Entry> entries) throws InterruptedIOException {
        for (var entry : entries) {
            check();
            try {
                server.deleteFile(VaultRemote.remote(folder, entry), root, true, false);
            } catch (Exception unavailable) {
                // 另一台设备可能已完成清理，残留记录下次读取时仍会去重。
            }
        }
    }
}
