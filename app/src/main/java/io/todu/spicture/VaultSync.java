package io.todu.spicture;

import android.content.Context;
import java.io.*;
import java.util.*;

/** 以原件 UUID 为身份，只有经过主密钥认证的删除记录才能删除另一台设备的原件。 */
final class VaultSync {
    private final Context context;
    private final BackupTransfers transfers;
    private final VaultKeys keys;
    private final VaultRemote remote;
    private final File root;
    int uploaded, downloaded, deleted, failed;
    boolean localChanged;

    VaultSync(Context context, BackupTarget target, BackupTransfers transfers) throws Exception {
        this.context = context;
        this.transfers = transfers;
        root = VaultStore.root(context);
        var prefs = Backup.prefs(context);
        keys = VaultKeys.load(prefs.getString(Backup.SESSION, ""), prefs.getString(VaultBackup.KEY, ""));
        remote = target.vault();
        byte[] config = remote.config(new TransferRead(transfers.stopped, 1, transfers.limits));
        if (config == null) remote.create(keys.config, transfers.stopped);
        else if (!Arrays.equals(keys.config, config)) throw new IOException();
    }

    private void check() throws InterruptedIOException {
        if (transfers.stopped.getAsBoolean()) throw new InterruptedIOException();
    }

    void run(boolean merge) throws Exception {
        check();
        VaultArchive.cleanPending(context);
        File queue = VaultBackup.pending(context, keys.id);
        var removed = remote.deletions(keys, queue, transfers);
        var uploads = new ArrayList<Media>();
        var downloads = new ArrayList<Media>();
        File[] dirs = root.listFiles();
        if (dirs == null && root.exists()) throw new IOException();
        if (dirs != null) for (var dir : dirs) {
            check();
            String id = dir.getName();
            if (!VaultStore.validId(id) || !new File(dir, "content").isFile()) continue;
            if (removed.contains(id)) {
                synchronized (VaultBackup.class) {
                    check();
                    VaultBackup.discard(dir);
                    dir.delete();
                }
                localChanged = true;
                deleted++;
                continue;
            }
            String name = id + ".spv";
            var existing = remote.files.remove(id);
            try {
                long size = VaultArchive.size(dir);
                if (existing == null) uploads.add(remote.file(name, size));
                else if (existing.size() != size) failed++;
            } catch (IOException unavailable) {
                failed++;
            }
        }
        // 只缺远端文件时按新增补传；缺少本机副本不能推断用户删除。
        for (var pair : remote.files.entrySet()) {
            check();
            var item = pair.getValue();
            if (removed.contains(pair.getKey())) {
                remote.remove(remote.remote(item));
                deleted++;
            } else if (merge && !new File(queue, pair.getKey()).exists()) {
                if (item.size() > 0) downloads.add(remote.remote(item));
                else failed++;
            }
        }
        int total = uploads.size() + downloads.size();
        try {
            transfer(uploads, true, 0, total);
        } finally {
            remote.writer.closeExtras();
        }
        transfer(downloads, false, uploads.size(), total);
    }

    private void transfer(List<Media> items, boolean upload, int offset, int total) throws Exception {
        for (int start = 0; start < items.size();) {
            check();
            int first = start;
            int width = Math.min(TransferBatch.width(items, first, upload && !remote.writer.smbTarget()),
                    transfers.limits.files(remote.server, upload, items.get(first).size));
            if (remote.server.yieldBandwidth()) width = 1;
            if (upload && width > 1) width = remote.writer.prepareBatch(width);
            int count = TransferBatch.queueSize(items, first, width);
            boolean[] success = new boolean[count];
            transfers.run(remote.server, items, first, width, count, offset, total, upload ? remote.writer : null, (index, read, bytes) -> {
                int slot = index - first;
                Media item = items.get(index);
                try {
                    if (upload) {
                        File dir = new File(root, item.name.substring(0, 36));
                        try (var input = VaultArchive.open(dir, keys, item.size)) {
                            remote.writer.forSlot(read.worker).putEncrypted(item, input, bytes);
                        }
                    } else VaultArchive.restore(context, keys, item, read, remote, bytes);
                    success[slot] = true;
                } catch (Exception failure) {
                    read.unsampled = true;
                    // 单个文件损坏不阻塞同批其他文件，取消信号交给批次统一处理。
                    bytes.check();
                }
            });
            for (int i = 0; i < count; i++) {
                if (!success[i]) failed++;
                else {
                    transfers.transferred += items.get(first + i).size;
                    if (upload) uploaded++;
                    else {
                        downloaded++;
                        localChanged = true;
                    }
                }
            }
            start += count;
        }
    }
}
