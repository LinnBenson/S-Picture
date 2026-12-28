package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.net.Uri;
import android.provider.MediaStore;
import android.widget.*;
import java.io.*;
import java.util.*;

/** 单选和多选共用进度与确认流程。导入整批通过校验后再请求删除原件。 */
final class VaultTransfer {
    private final Gallery g;
    private final List<Media> items;
    private final boolean restore;
    private final Server source;
    private final String album, data;
    private final VaultRestore destination;
    private final Set<String> prompted = new HashSet<>();
    private final AppSheet sheet;
    private final TextView label;
    private final ProgressBar bar;
    private volatile boolean cancelled;
    private final NetworkConcurrency.Transfer limits;
    private volatile TransferBatch active;
    private int completed, fallback;
    private boolean originalDenied;

    VaultTransfer(Gallery g, List<Media> items, boolean restore) {
        this.g = g;
        this.items = items;
        this.restore = restore;
        source = g.net.server;
        album = items.get(0).remote == null ? "" : g.album;
        data = album.isEmpty() ? "" : g.prefs.getString(album, "");
        limits = new NetworkConcurrency.Transfer(g.prefs);
        destination = restore ? new VaultRestore(g, this::stopped, limits) : null;
        sheet = g.sheet();
        label = g.label("", 15, false);
        bar = new ProgressBar(g, null, android.R.attr.progressBarStyleHorizontal);
    }

    void start() {
        if (restore) {
            for (var item : items) {
                var target = destination.match(item);
                if (target == null || g.prefs.contains(AlbumPasswords.slot(target.key()))
                        || !prompted.add(target.key())) continue;
                g.net.keys.prompt(target.key(), target.label(g), tr(R.string.ui_connect), login -> {
                    destination.login(target.key(), login);
                    start();
                });
                return;
            }
        }
        g.vault.busy = true;
        var body = g.sheetBody(sheet, restore ? tr(R.string.ui_restore_active) : tr(R.string.ui_encrypting));
        g.pad(label, 20, 8);
        body.addView(label, -1, -2);
        g.pad(bar, 20, 0);
        body.addView(bar, -1, g.dp(24));
        sheet.setOnCancelListener(d -> {
            cancelled = true;
            var batch = active;
            if (batch != null) batch.abort();
            if (destination != null) destination.abort();
        });
        sheet.present(body, true);
        if (!album.isEmpty()) g.net.previews.pause(this, true);
        g.io.execute(this::run);
    }

    private boolean stopped() {
        return cancelled || g.isDestroyed() || Thread.currentThread().isInterrupted();
    }

    private void report(int sum, int slot, int value) {
        int index = completed + slot;
        boolean upload = restore && !items.get(index).vault.album().isEmpty();
        int units = upload ? 100 : 200;
        int progress = (int) ((completed * (long) units + sum) / ((long) units * items.size()));
        g.runOnUiThread(() -> {
            if (!sheet.isShowing()) return;
            label.setText((index + 1) + " / " + items.size() + "   "
                    + (value > 100 ? tr(R.string.ui_verify_progress) + (value - 100) : value) + "%");
            bar.setProgress(progress);
        });
    }

    private void addLocal(Media item, TransferBytes bytes) throws Exception {
        var resolver = g.getContentResolver();
        try (var file = VaultStore.original(resolver, item.uri);
             var input = file.createInputStream()) {
            long modified = PhotoTimes.modified(resolver, item, file.getParcelFileDescriptor());
            VaultStore.add(g, item, input, "", "", modified, bytes);
        } catch (SecurityException | UnsupportedOperationException failure) {
            originalDenied = !MediaManagement.originalAllowed(g);
            throw failure;
        }
    }

    private void addRemote(Media item, String identity, TransferRead read, TransferBytes bytes) throws Exception {
        try (var input = RemoteActions.transferInput(g, source, item, read)) {
            VaultStore.add(g, item, input, album, identity, item.time, bytes);
        }
    }

    private void restoreItem(Media item, int slot, int width, TransferRead read, TransferBytes bytes) throws Exception {
        boolean local = destination.write(item, slot, width, read, bytes);
        VaultBackup.remove(g, item.vault);
        if (local) {
            synchronized (this) { fallback++; }
        }
    }

    // 任务组全部收尾后才能更换还原目录。中断时也要统计已经安全发布的文件。
    private void networkGroup(int width, String identity) throws Exception {
        int first = completed;
        var batch = new TransferBatch(width, limits, this::stopped, !restore, (sum, slot, value, values) -> report(sum, slot, value));
        batch.observe(restore ? destination.server() : source, restore, false);
        if (!restore) batch.queued(TransferBatch.queueSize(items, first, width));
        active = batch;
        try {
            batch.run(items, first, (index, read, bytes) -> {
                Media item = items.get(index);
                if (restore) restoreItem(item, read.worker, width, read, bytes);
                else addRemote(item, identity, read, bytes);
            });
        } finally {
            completed += batch.completed();
            active = null;
        }
    }

    private void run() {
        boolean success = false;
        try (var target = destination) {
            String identity = album.isEmpty() ? "" : AlbumSource.vault(g, album, data);
            while (completed < items.size() && !stopped()) {
                Media item = items.get(completed);
                if (restore && !item.vault.album().isEmpty()) {
                    networkGroup(target.prepare(items, completed), identity);
                } else if (!album.isEmpty()) {
                    networkGroup(Math.min(limits.files(source, false, items.get(completed).size), TransferBatch.width(items, completed)), identity);
                } else {
                    // 本机原件仍逐个处理，不为本地加密创建网络通道。
                    var bytes = new TransferBytes(item.size, true, this::stopped).report((percent, check) -> {
                        int value = (check ? 100 : 0) + percent;
                        report(value, 0, value);
                    });
                    if (restore) restoreItem(item, 0, 1, null, bytes);
                    else addLocal(item, bytes);
                    completed++;
                }
            }
            if (!restore && album.isEmpty() && !stopped()) AlbumTransfer.checkLocalSources(g, items);
            success = !stopped() && completed == items.size();
        } catch (Exception failure) {
            // 失败或取消时不再请求删除源文件，已完成的加密副本仍可查看。
        }
        if (completed > 0) VaultBackup.changed(g);
        boolean done = success;
        g.runOnUiThread(() -> finish(done));
    }

    private void finish(boolean success) {
        g.vault.busy = false;
        if (g.isDestroyed()) return;
        if (!album.isEmpty()) g.net.previews.pause(this, false);
        boolean visible = sheet.isShowing();
        sheet.dismiss();
        if (restore) {
            if (completed > 0) {
                if (g.vault.open()) {
                    if (g.viewer != null) g.viewer.close();
                    g.selection.clear();
                    g.vault.refresh();
                }
                g.reload();
            }
            g.toast((success ? "" : tr(R.string.ui_restore_interrupted)) + tr(R.string.ui_restore_complete_prefix) + completed + tr(R.string.ui_item_unit)
                    + (fallback > 0 ? tr(R.string.ui_including) + fallback + tr(R.string.ui_saved_to) + VaultStore.FALLBACK : ""));
            return;
        }
        if (!success || !visible || cancelled || (album.isEmpty() && !g.foreground())) {
            String reason = cancelled ? tr(R.string.ui_canceled) : originalDenied ? tr(R.string.ui_allow_photo_location_access_to_keep) : tr(R.string.ui_encryption_or_verification_incomplete);
            g.toast(reason + (completed > 0 ? tr(R.string.ui_encrypted_suffix) + completed + tr(R.string.ui_item_unit) : "") + tr(R.string.ui_originals_kept));
            return;
        }
        if (!album.isEmpty()) {
            if (g.foreground() && source == g.net.server && album.equals(g.album)
                    && data.equals(g.prefs.getString(album, null)))
                g.net.confirmEncryptedSourceDeletion(items);
            else g.toast(tr(R.string.ui_encrypted_server_originals_kept));
            return;
        }
        try {
            var uris = new ArrayList<Uri>();
            for (var item : items) uris.add(item.uri);
            var request = MediaStore.createDeleteRequest(g.getContentResolver(), uris);
            g.toast(tr(R.string.ui_encrypted_status));
            new Actions(g, items.get(0)).confirm(request, () -> {
                g.discardLocal(items);
                g.selection.clear();
                if (g.viewer != null) g.viewer.close();
                g.reload();
            });
        } catch (RuntimeException error) {
            g.toast(tr(R.string.ui_encrypted_local_originals_kept));
        }
    }
}
