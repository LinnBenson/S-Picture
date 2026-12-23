package io.todu.spicture;

import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.widget.TextView;
import android.widget.ProgressBar;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;

/** 单选和多选共用传输流程。服务器直接移动先确认，中转移动在写入完成后确认移除原件。 */
final class AlbumTransfer {
    static final int PICK_FOLDER = 83;
    private final Gallery g;
    private final List<Media> items;
    private final NetworkConcurrency.Transfer limits;
    private final boolean move;
    private final boolean fromNetwork;
    private Uri tree;
    private String targetVolume;
    private boolean upload;
    private final AppSheet dialog;
    private final TextView status, phase;
    private final ProgressBar progress;
    private volatile boolean cancelled;
    private String targetLabel = "本机";
    private int completed, displayed = -1;
    private volatile TransferBatch active;
    private final Server source;
    private final String sourceKey, sourceRoot;
    private final int generation;
    private final HashSet<Media> moved = new HashSet<>();
    private boolean direct;
    private volatile boolean relaying;
    private String targetScope;

    AlbumTransfer(Gallery g, List<Media> items, boolean move) {
        this.g = g;
        this.items = List.copyOf(items);
        limits = new NetworkConcurrency.Transfer(g.prefs);
        this.move = move;
        fromNetwork = items.get(0).remote != null;
        source = fromNetwork ? g.net.server : null;
        sourceKey = g.album;
        sourceRoot = g.net.path;
        generation = g.net.generation;
        dialog = g.sheet();
        status = g.label("", 16, false);
        status.setMaxLines(2);
        status.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        phase = g.label("", 14, false);
        progress = new ProgressBar(g, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setMax(100);
    }

    // 从相册列表进入时提供起始目录，最终只写入用户在系统选择器中确认的位置。
    void pickFolder(String path) {
        pickFolder(path, null);
    }

    void pickFolder(String path, String volume) {
        if (g.folderTransfer != null) return;
        g.folderTransfer = this;
        try {
            var intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            var album = path == null ? null : g.albums.get(path);
            if (volume == null && album != null && !album.isEmpty())
                volume = MediaStore.getVolumeName(album.get(0).uri);
            if (volume != null) {
                String root = MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volume)
                        ? "primary" : volume.toUpperCase(java.util.Locale.ROOT);
                String folder = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", root + ":" + folder));
            }
            g.startActivityForResult(intent, PICK_FOLDER);
        } catch (RuntimeException error) {
            g.folderTransfer = null;
            g.toast("无法打开文件夹选择器");
        }
    }

    void toFolder(Uri uri) {
        // 系统选目录期间页面可能重建，避免把旧选择交给新的相册连接。
        if (!(g instanceof ShareReceiver) && (g.selection.active ? !items.equals(g.selection.snapshot())
                : g.viewer == null || items.size() != 1 || g.viewer.m != items.get(0))) {
            g.toast("所选内容已变更，请重新选择");
            return;
        }
        tree = uri;
        targetLabel = "所选文件夹";
        start(null, null);
    }

    void upload(SavedConnection album, boolean browseServer) {
        upload = true;
        targetLabel = "「" + album.label(g) + "」";
        new TransferTarget(g, album, browseServer, (server, path) -> {
            boolean same = server.sameAccount(source);
            if (move && (same || album.key().equals(sourceKey))
                    && items.stream().anyMatch(m -> path.equals(m.path))) {
                release(server);
                g.toast("请选择其他目录");
                return;
            }
            if (browseServer) targetLabel = "「" + server.host() + path + "」";
            targetScope = g.net.cacheScope(album.key());
            direct = same && (!move || items.stream().allMatch(m -> server.sameVolume(m, path)));
            if (!move || !direct) {
                start(path, server);
                return;
            }
            // 此时尚未产生副本，取消确认只需关闭目标连接。
            String text = "将 " + items.size() + " 项移到「" + server.host() + path + "」？";
            g.prompt("移动", g.label(text, 16, false), "移动", () -> {
                start(path, server);
                return true;
            }, () -> release(server));
        }).open();
    }

    private void release(Server server) {
        if (g.net.uploadServer == server) g.net.uploadServer = null;
        ReadCancellation.closeAsync(server::close);
    }

    void toLocal(String path) {
        if (path != null && !(g instanceof ShareReceiver)) {
            var album = g.albums.get(path);
            if (album == null || album.isEmpty()) {
                g.toast("目标相册已变更，请重新选择");
                return;
            }
            targetVolume = MediaStore.getVolumeName(album.get(0).uri);
            targetLabel = "「" + g.title(path) + "」";
        }
        upload = false;
        start(path, null);
    }

    private void addProgress(android.widget.LinearLayout body) {
        g.pad(status, 20, 8);
        body.addView(status, -1, -2);
        g.pad(progress, 20, 0);
        body.addView(progress, -1, g.dp(12));
        g.pad(phase, 20, 8);
        body.addView(phase, -1, -2);
    }

    // 系统直接调整媒体库路径，不提供可取消的字节流或百分比。
    void moveLocal(String path, Runnable done) {
        var body = g.box(true);
        status.setText(items.get(0).name);
        phase.setText("正在移动");
        addProgress(body);
        dialog.setCancelable(false);
        dialog.getBehavior().setDraggable(false);
        dialog.present(body, true);
        g.io.execute(() -> {
            try {
                var values = new android.content.ContentValues();
                values.put("relative_path", path);
                for (var item : items) {
                    if (stopped()) break;
                    if (!path.equals(item.path)
                            && g.getContentResolver().update(item.uri, values, null, null) != 1) break;
                    int count = ++completed;
                    g.runOnUiThread(() -> {
                        status.setText(count + " / " + items.size() + "   " + item.name);
                        progress.setIndeterminate(false);
                        progress.setProgress(count * 100 / items.size());
                    });
                }
            } catch (RuntimeException failure) {
                // 系统逐项移动，出错时保留已经完成的变更。
            }
            g.runOnUiThread(() -> {
                dialog.dismiss();
                if (g.isDestroyed()) return;
                if (completed < items.size()) g.toast("移动中断，已完成 " + completed + " 项");
                if (completed > 0) {
                    g.selection.clear();
                    done.run();
                }
            });
        });
    }

    private void report(int sum, int slot, int percent) {
        int index = completed + slot;
        int overall = (int) ((completed * 100L + sum) / items.size());
        g.runOnUiThread(() -> {
            if (!dialog.isShowing() || cancelled) return;
            if (displayed != index) {
                displayed = index;
                status.setText((index + 1) + " / " + items.size() + "   " + items.get(index).name);
            }
            progress.setIndeterminate(false);
            progress.setProgress(overall);
            phase.setText((move ? "正在移动 " : "正在复制 ") + percent + "%");
        });
    }

    private void start(String destination, Server target) {
        if (fromNetwork && (sourceKey == null || source == null || source != g.net.server || generation != g.net.generation
                || !sourceKey.equals(g.album) || (direct && move && !g.net.containsFiles(sourceKey, items))
                || (g.selection.active ? !items.equals(g.selection.snapshot())
                    : g.viewer == null || g.viewer.m != items.get(0)))) {
            if (target != null) release(target);
            g.toast("所选内容已变更，请重新选择");
            return;
        }
        if (direct && move) g.net.stopScanForRemoval();
        var body = g.sheetBody(dialog, move ? "正在移动" : "正在复制");
        status.setText("准备中");
        addProgress(body);
        dialog.setOnCancelListener(d -> {
            cancelled = true;
            var batch = active;
            if (batch != null) batch.abort();
            if (target != null) target.abortTransfer();
            if (!direct || !move || relaying) g.toast("已取消，原件和副本均已保留");
        });
        var viewer = fromNetwork ? g.viewer : null;
        dialog.setOnDismissListener(d -> {
            if (fromNetwork) g.net.previews.pause(this, false);
            if (viewer != null && viewer == g.viewer) viewer.originals.ready();
        });
        if (viewer != null) viewer.originals.pauseAhead();
        if (fromNetwork) g.net.previews.pause(this, true);
        dialog.present(body, true);
        g.io.execute(() -> run(destination, target));
    }

    private void run(String destination, Server target) {
        Exception failure = null;
        boolean network = fromNetwork || target != null;
        if (network) g.net.previews.slots.transfer(true);
        try (Server owned = target) {
            ServerUpload writer = owned == null ? null : owned.uploader(destination);
            ServerTransfer nativeTransfer = direct ? writer.direct(sourceRoot) : null;
            DocumentFolder folder = null;
            while (completed < items.size() && !stopped()) {
                var item = items.get(completed);
                report(0, 0, 0);
                var bytes = new TransferBytes(item.size, false, this::stopped);
                if (tree != null && folder == null)
                    folder = new DocumentFolder(g.getContentResolver(), tree, bytes);
                if (nativeTransfer != null && nativeTransfer.run(item, move, bytes)) {
                    if (move) {
                        moved.add(item);
                        item.removed = true;
                        item.autoCoverAlbum = null;
                        source.discard(item);
                    }
                    report(100, 0, 100);
                } else {
                    // 已经直接移动了部分文件时，不能再对整批发起删除确认。
                    if (!moved.isEmpty()) throw new IOException("部分项目无法直接移动");
                    if (move) {
                        nativeTransfer = null;
                        relaying = true;
                    }
                    // 文档提供方共享目录状态，直接操作与中转不能混排。
                    boolean parallel = network && !direct && folder == null;
                    int width = parallel ? TransferBatch.width(items, completed) : 1;
                    // 未知大小的分享流逐项暂存，避免多个大视频同时占用缓存。
                    if (g instanceof ShareReceiver) {
                        for (int slot = 0; slot < width; slot++) {
                            if (items.get(completed + slot).size <= 0) {
                                width = Math.max(1, slot);
                                break;
                            }
                        }
                    }
                    width = Math.min(width, limits.files(owned != null && owned.sftp()));
                    if (writer != null && width > 1) width = writer.prepareBatch(width);
                    copyGroup(width, writer, folder, destination);
                    continue;
                }
                completed++;
            }
            // 最后一项写完时也可能收到取消。中断不能绕过源版本检查进入删除确认。
            if (stopped()) throw new java.io.InterruptedIOException();
            if (move && !fromNetwork) checkLocalSources(g, items);
            if (stopped()) throw new java.io.InterruptedIOException();
        } catch (Exception error) {
            failure = error;
        } finally {
            if (network) g.net.previews.slots.transfer(false);
            if (upload && g.net.uploadServer == target) g.net.uploadServer = null;
        }
        if (targetScope != null && completed > 0) DirectoryIndex.remove(g, targetScope);
        if (!moved.isEmpty()) g.net.invalidateRemoved(moved, sourceKey, sourceRoot);
        Exception result = failure;
        g.runOnUiThread(() -> finish(result));
    }

    private void copyGroup(int width, ServerUpload writer, DocumentFolder folder, String destination)
            throws Exception {
        var batch = new TransferBatch(width, limits, this::stopped, false, this::report);
        active = batch;
        try {
            batch.run(items, completed, (index, read, bytes) -> {
                Media item = items.get(index);
                if (item.size <= 0 && g instanceof ShareReceiver receiver) {
                    receiver.copyStream(item, destination, writer == null ? null : writer.forSlot(index - completed),
                            folder, read.signal);
                    return;
                }
                if (fromNetwork || writer != null || (move && destination != null))
                    bytes.network(writer != null && writer.smbTarget(), move, read::abort);
                if (!fromNetwork && writer != null && writer.smbTarget()) bytes.localSmb(width, limits.smbUpload());
                bytes.check();
                try (var input = fromNetwork ? RemoteActions.transferInput(g, source, item, read)
                        : g.getContentResolver().openInputStream(item.uri)) {
                    if (input == null) throw new IOException("无法打开原件");
                    if (writer != null) writer.forSlot(index - completed).put(item, input, false, bytes);
                    else if (folder != null) folder.copy(item, input, bytes);
                    else if (g instanceof ShareReceiver receiver)
                        receiver.save(item, destination, input, bytes);
                    else MediaDestination.save(g, item, destination, targetVolume, input, bytes, false);
                }
            });
        } finally {
            completed += batch.completed();
            active = null;
        }
    }

    private boolean stopped() {
        return cancelled || g.isDestroyed() || Thread.currentThread().isInterrupted()
                || (fromNetwork && generation != g.net.generation);
    }

    static void checkLocalSources(Gallery g, List<Media> items) throws IOException {
        String[] fields = {"_size", "generation_modified"};
        for (var item : items) {
            try (var c = g.getContentResolver().query(item.uri, fields, null, null, null)) {
                if (c == null || !c.moveToFirst() || c.getLong(0) != item.size
                        || c.getLong(1) != item.modified) throw new IOException();
            }
        }
    }

    private void finish(Exception error) {
        if (g.isDestroyed()) return;
        if (fromNetwork && generation != g.net.generation) {
            dialog.dismiss();
            return;
        }
        if (g instanceof ShareReceiver receiver) {
            dialog.dismiss();
            receiver.complete(completed, items.size(), cancelled, error);
            return;
        }
        if (move && direct && !relaying) {
            dialog.dismiss();
            g.net.showRemoved(moved, sourceKey);
            String count = moved.isEmpty() ? (cancelled ? "已取消" : "移动未完成")
                    : "已移动 " + moved.size() + " 项";
            if (error != null || cancelled) count += "，请刷新目录确认";
            g.toast(count);
            return;
        }
        if (!dialog.isShowing()) {
            if (cancelled && !upload && completed > 0) g.reload();
            return;
        }
        dialog.dismiss();
        if (fromNetwork && !upload && completed > 0) g.reload();
        if (cancelled || error != null || completed != items.size()) {
            String reason = cancelled ? "已取消" : "传输失败";
            g.toast(reason + (completed > 0 ? "，已复制 " + completed + " 项" : "") + "，原件已保留");
            return;
        }
        if (!move) {
            g.toast("已复制 " + completed + " 项");
            if (g.selection.active) g.finishSelection();
            if (!upload && !fromNetwork) new Actions(g, items.get(0)).refresh();
        } else if (!fromNetwork) {
            confirmTrash();
        } else {
            g.net.confirmDelete(items, targetLabel);
        }
    }

    private void confirmTrash() {
        var uris = new ArrayList<Uri>();
        for (var item : items) uris.add(item.uri);
        try {
            var request = MediaStore.createTrashRequest(g.getContentResolver(), uris, true);
            g.toast("已复制到" + targetLabel + "，请确认将本机原件移入回收站");
            new Actions(g, items.get(0)).confirm(request, () -> {
                g.discardLocal(items);
                g.selection.clear();
                if (g.viewer != null) g.viewer.close();
                g.reload();
            });
        } catch (RuntimeException failure) {
            g.toast("已复制到" + targetLabel + "，本机原件已保留");
        }
    }
}
