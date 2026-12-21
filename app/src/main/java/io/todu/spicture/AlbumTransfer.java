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

/** 单选和多选共用传输流程。复制阶段可取消，所有副本校验完成后再单独确认移除原件。 */
final class AlbumTransfer {
    static final int PICK_FOLDER = 83;
    private final Gallery g;
    private final List<Media> items;
    private final boolean move;
    private final boolean fromNetwork;
    private Uri tree;
    private boolean upload;
    private final AppSheet dialog;
    private final TextView status, phase;
    private final ProgressBar progress;
    private volatile boolean cancelled;
    private String targetLabel = "本机";
    private int completed;

    AlbumTransfer(Gallery g, List<Media> items, boolean move) {
        this.g = g;
        this.items = items;
        this.move = move;
        fromNetwork = items.get(0).remote != null;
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
        if (g.folderTransfer != null) return;
        g.folderTransfer = this;
        try {
            var intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            var album = path == null ? null : g.albums.get(path);
            if (album != null && !album.isEmpty()) {
                String volume = MediaStore.getVolumeName(album.get(0).uri);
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
        if (g.selection.active ? !items.equals(g.selection.snapshot())
                : g.viewer == null || items.size() != 1 || g.viewer.m != items.get(0)) {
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
            if (move && album.key().equals(g.album) && items.stream().anyMatch(m -> path.equals(m.path))) {
                if (g.net.uploadServer == server) g.net.uploadServer = null;
                g.io.execute(server::close);
                g.toast("请选择其他目录");
                return;
            }
            if (browseServer) targetLabel = "「" + album.endpoint().host() + path + "」";
            start(path, server);
        }).open();
    }

    void toLocal(String path) {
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
        dialog.present(body, false);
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

    private void report(int percent, boolean checking) {
        // 进度条表示整批进度，旁边的百分比表示当前文件所在阶段的进度。
        int stages = move ? 2 : 1;
        int stage = completed * stages + (checking ? 1 : 0);
        int overall = (int) ((stage * 100L + percent) / (items.size() * stages));
        g.runOnUiThread(() -> {
            if (!dialog.isShowing() || cancelled) return;
            progress.setIndeterminate(false);
            progress.setProgress(overall);
            phase.setText((checking ? "正在校验 " : move ? "正在移动 " : "正在复制 ") + percent + "%");
        });
    }

    private void start(String destination, Server target) {
        var body = g.sheetBody(dialog, move ? "正在移动" : "正在复制");
        status.setText("准备中");
        addProgress(body);
        dialog.setOnCancelListener(d -> {
            cancelled = true;
            g.toast("已取消，原件和副本均已保留");
        });
        dialog.setOnDismissListener(d -> {
            if (fromNetwork) g.net.previews.pause(false);
        });
        if (fromNetwork) g.net.previews.pause(true);
        dialog.present(body, false);
        Server existing = g.net.server;
        g.io.execute(() -> {
            try (Server owned = target) {
                DocumentFolder folder = null;
                ServerUpload writer = upload
                        ? owned.uploader(destination) : null;
                for (var item : items) {
                    if (stopped()) break;
                    String label = (completed + 1) + " / " + items.size() + "   " + item.name;
                    g.runOnUiThread(() -> status.setText(label));
                    var bytes = new TransferBytes(item.size, move, this::stopped).report(this::report);
                    if (tree != null && folder == null)
                        folder = new DocumentFolder(g.getContentResolver(), tree, bytes);
                    try (var source = fromNetwork
                            ? existing.source(item.remote, item.size, this::stopped) : null;
                            var input = source == null
                                    ? g.getContentResolver().openInputStream(item.uri) : source.input()) {
                        if (input == null) throw new IOException("无法打开原件");
                        if (writer != null) writer.put(item, input, move, bytes);
                        else if (folder != null) folder.copy(item, input, bytes, move);
                        else new Actions(g, item).copy(destination, input, bytes, move);
                        if (move && fromNetwork && (existing.sftp() || existing.dav != null))
                            bytes.remember(item);
                    }
                    completed++;
                }
                if (move && !fromNetwork && !stopped()) checkLocalSources(g, items);
                g.runOnUiThread(() -> finish(null));
            } catch (Exception error) {
                g.runOnUiThread(() -> finish(error));
            } finally {
                if (upload && g.net.uploadServer == target) g.net.uploadServer = null;
            }
        });
    }

    private boolean stopped() {
        return cancelled || g.isDestroyed() || Thread.currentThread().isInterrupted();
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
