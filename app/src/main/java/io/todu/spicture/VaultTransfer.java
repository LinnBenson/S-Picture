package io.todu.spicture;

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
    private final ReadCancellation read = new ReadCancellation(this::stopped);
    private int completed, fallback;

    VaultTransfer(Gallery g, List<Media> items, boolean restore) {
        this.g = g;
        this.items = items;
        this.restore = restore;
        source = g.net.server;
        album = items.get(0).remote == null ? "" : g.album;
        data = album.isEmpty() ? "" : g.prefs.getString(album, "");
        destination = restore ? new VaultRestore(g, this::stopped) : null;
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
                g.net.keys.prompt(target.key(), target.label(g), "连接", login -> {
                    destination.login(target.key(), login);
                    start();
                });
                return;
            }
        }
        g.vault.busy = true;
        var body = g.sheetBody(sheet, restore ? "正在还原" : "正在加密");
        g.pad(label, 20, 8);
        body.addView(label, -1, -2);
        g.pad(bar, 20, 0);
        body.addView(bar, -1, g.dp(24));
        sheet.setOnCancelListener(d -> {
            cancelled = true;
            read.abort();
            if (destination != null) destination.abort();
        });
        sheet.present(body, false);
        if (!album.isEmpty()) g.net.previews.pause(this, true);
        g.io.execute(this::run);
    }

    private boolean stopped() {
        return cancelled || g.isDestroyed() || Thread.currentThread().isInterrupted();
    }

    private TransferBytes transfer(Media item) {
        int index = completed;
        return new TransferBytes(item.size, true, this::stopped).report((percent, check) -> {
            int progress = (int) ((index * 200L + (check ? 100 : 0) + percent) / (2L * items.size()));
            g.runOnUiThread(() -> {
                if (!sheet.isShowing()) return;
                label.setText((index + 1) + " / " + items.size() + "   "
                        + (check ? "校验 " : "") + percent + "%");
                bar.setProgress(progress);
            });
        });
    }

    private void run() {
        boolean success = false;
        try (var target = destination) {
            String identity = album.isEmpty() ? "" : AlbumSource.vault(g, album, data);
            for (Media item : items) {
                if (stopped()) break;
                if (restore) {
                    if (target.write(item, () -> transfer(item))) fallback++;
                    item.vault.remove();
                } else if (item.remote == null) {
                    try (var input = g.getContentResolver().openInputStream(item.uri)) {
                        VaultStore.add(g, item, input, "", "", transfer(item));
                    }
                } else {
                    try (var input = RemoteActions.transferInput(g, source, item, read)) {
                        var bytes = transfer(item);
                        VaultStore.add(g, item, input, album, identity, bytes);
                        if (source.sftp() || source.dav != null) bytes.remember(item);
                    }
                }
                completed++;
            }
            if (!restore && album.isEmpty() && !stopped()) AlbumTransfer.checkLocalSources(g, items);
            success = !stopped() && completed == items.size();
        } catch (Exception failure) {
            // 失败或取消时不再请求删除源文件，已完成的加密副本仍可查看。
        }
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
            g.toast((success ? "" : "还原中断，") + "已还原 " + completed + " 项"
                    + (fallback > 0 ? "，其中 " + fallback + " 项保存到 " + VaultStore.FALLBACK : ""));
            return;
        }
        if (!success || !visible || cancelled || (album.isEmpty() && !g.foreground())) {
            String reason = cancelled ? "已取消" : "加密或校验未完成";
            g.toast(reason + (completed > 0 ? "，已加密 " + completed + " 项" : "") + "，原件已保留");
            return;
        }
        if (!album.isEmpty()) {
            if (source == g.net.server && album.equals(g.album) && data.equals(g.prefs.getString(album, null)))
                g.net.removeEncryptedSources(items);
            else g.toast("已加密，服务器原件已保留");
            return;
        }
        try {
            var uris = new ArrayList<Uri>();
            for (var item : items) uris.add(item.uri);
            var request = MediaStore.createDeleteRequest(g.getContentResolver(), uris);
            g.toast("已加密，取消删除可保留本机原件");
            new Actions(g, items.get(0)).confirm(request, () -> {
                g.discardLocal(items);
                g.selection.clear();
                if (g.viewer != null) g.viewer.close();
                g.reload();
            });
        } catch (RuntimeException error) {
            g.toast("已加密，本机原件已保留");
        }
    }
}
