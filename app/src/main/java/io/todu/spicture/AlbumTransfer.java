package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.net.Uri;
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
    private String targetLabel = tr(R.string.ui_this_device);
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
        if (path != null) {
            String disk = volume == null ? AlbumAccess.volume(g, path) : volume;
            if (MediaDestination.downloads(path)) {
                toLocal(path);
                return;
            }
            Runnable start = () -> {
                Uri folder = new AlbumAccess(g).folder(disk, path);
                if (folder != null) toFolder(folder);
                else g.toast(tr(R.string.ui_grant_folder_access_again));
            };
            Uri granted = new AlbumAccess(g).folder(disk, path);
            if (granted != null) toFolder(granted);
            else AlbumAccess.request(g, disk, path, start);
            return;
        }
        g.folderTransfer = this;
        try {
            g.startActivityForResult(AlbumAccess.picker(null, null), PICK_FOLDER);
        } catch (RuntimeException error) {
            g.folderTransfer = null;
            g.toast(tr(R.string.ui_could_not_open_folder_picker));
        }
    }

    void toFolder(Uri uri) {
        // 系统选目录期间页面可能重建，避免把旧选择交给新的相册连接。
        if (!(g instanceof ShareReceiver) && (g.selection.active ? !items.equals(g.selection.snapshot())
                : g.viewer == null || items.size() != 1 || g.viewer.m != items.get(0))) {
            g.toast(tr(R.string.ui_selection_changed_select_again));
            return;
        }
        tree = uri;
        targetLabel = tr(R.string.ui_selected_folder);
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
                g.toast(tr(R.string.ui_select_a_different_folder));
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
            String text = tr(R.string.ui_confirm_remote_move, items.size(), server.host() + path);
            g.prompt(tr(R.string.ui_move_action), g.label(text, 16, false), tr(R.string.ui_move_action), () -> {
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
                g.toast(tr(R.string.ui_destination_changed_select_again));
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
        phase.setText(tr(R.string.ui_moving));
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
                if (completed < items.size()) g.toast(tr(R.string.ui_move_interrupted_completed) + completed + tr(R.string.ui_item_unit));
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
            phase.setText((move ? tr(R.string.ui_moving_progress) : tr(R.string.ui_copying)) + percent + "%");
        });
    }

    private void start(String destination, Server target) {
        if (fromNetwork && (sourceKey == null || source == null || source != g.net.server || generation != g.net.generation
                || !sourceKey.equals(g.album) || (direct && move && !g.net.containsFiles(sourceKey, items))
                || (g.selection.active ? !items.equals(g.selection.snapshot())
                    : g.viewer == null || g.viewer.m != items.get(0)))) {
            if (target != null) release(target);
            g.toast(tr(R.string.ui_selection_changed_select_again));
            return;
        }
        if (direct && move) g.net.stopScanForRemoval();
        var body = g.sheetBody(dialog, move ? tr(R.string.ui_moving) : tr(R.string.ui_copying_status));
        status.setText(tr(R.string.ui_preparing));
        addProgress(body);
        dialog.setOnCancelListener(d -> {
            cancelled = true;
            var batch = active;
            if (batch != null) batch.abort();
            if (target != null) target.abortTransfer();
            if (!direct || !move || relaying) g.toast(tr(R.string.ui_canceled_both_copies_were_kept));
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
            // SFTP 没有服务端复制指令，直接使用可并发的中转队列。
            ServerTransfer nativeTransfer = direct && (move || !owned.sftp()) ? writer.direct(sourceRoot) : null;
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
                    // WebDAV 明确拒绝 COPY 后，余下项目也直接中转，避免逐个重复试探。
                    if (nativeTransfer != null && nativeTransfer.unsupported()) nativeTransfer = null;
                    // 文档提供方共享目录状态，直接操作与中转不能混排。
                    boolean parallel = network && nativeTransfer == null && folder == null;
                    boolean singleStream = !fromNetwork && writer != null && !writer.smbTarget();
                    int width = parallel ? TransferBatch.width(items, completed, singleStream) : 1;
                    width = Math.min(width, limits.files(owned, true, items.get(completed).size));
                    if (fromNetwork) width = Math.min(width, limits.files(source, false, items.get(completed).size));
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
        var batch = new TransferBatch(width, limits, this::stopped, false,
                (sum, slot, value, values) -> report(sum, slot, value));
        batch.observe(writer == null ? source : writer.server(), writer != null, false);
        if (!(g instanceof ShareReceiver)) batch.queued(TransferBatch.queueSize(items, completed, width));
        active = batch;
        try {
            batch.run(items, completed, (index, read, bytes) -> {
                Media item = items.get(index);
                if (item.size <= 0 && g instanceof ShareReceiver receiver) {
                    receiver.copyStream(item, destination, writer == null ? null : writer.forSlot(read.worker),
                            folder, read.signal);
                    return;
                }
                if (fromNetwork || writer != null || (move && destination != null))
                    bytes.network(writer != null && writer.smbTarget(), move, read::abort);
                if (writer != null && writer.smbTarget())
                    bytes.smbUpload(fromNetwork ? width * 2 : width, limits.smbUpload());
                bytes.check();
                try (var input = fromNetwork ? RemoteActions.transferInput(g, source, item, read)
                        : g.getContentResolver().openInputStream(item.uri)) {
                    if (input == null) throw new IOException("无法打开原件");
                    if (writer != null) writer.forSlot(read.worker).put(item, input, false, bytes);
                    else if (folder != null) folder.copy(item, input, bytes);
                    else if (g instanceof ShareReceiver receiver)
                        receiver.save(item, destination, input, bytes);
                    else MediaDestination.save(g, item, destination, targetVolume, input, bytes, null);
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
            String count = moved.isEmpty() ? (cancelled ? tr(R.string.ui_canceled) : tr(R.string.ui_move_incomplete))
                    : tr(R.string.ui_moved) + moved.size() + tr(R.string.ui_item_unit);
            if (error != null || cancelled) count += tr(R.string.ui_refresh_the_folder_to_check);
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
            String reason = cancelled ? tr(R.string.ui_canceled) : tr(R.string.ui_transfer_failed);
            g.toast(reason + (completed > 0 ? tr(R.string.ui_copied) + completed + tr(R.string.ui_item_unit) : "") + tr(R.string.ui_originals_kept));
            return;
        }
        if (!move) {
            g.toast(tr(R.string.ui_copied_prefix) + completed + tr(R.string.ui_item_unit));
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
            g.toast(tr(R.string.ui_copied_to) + targetLabel + tr(R.string.ui_confirm_moving_local_originals_to_trash));
            new Actions(g, items.get(0)).confirm(request, () -> {
                g.discardLocal(items);
                g.selection.clear();
                if (g.viewer != null) g.viewer.close();
                g.reload();
            });
        } catch (RuntimeException failure) {
            g.toast(tr(R.string.ui_copied_to) + targetLabel + tr(R.string.ui_local_originals_kept));
        }
    }
}
