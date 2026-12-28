package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.PendingIntent;
import android.net.Uri;
import android.provider.MediaStore;
import android.text.format.Formatter;
import java.io.*;
import java.util.*;

/** 释放空间只删除本机副本。普通同步按名称去重，不能用同名记录直接证明内容一致。 */
final class BackupRelease {
    static final int REQUEST = 56, LOCATION = 78;
    private static final int LIMIT = 2000;
    private final Gallery g;
    private final String path, key, source, name;
    private final List<BackupIndex.Copy> verified = new ArrayList<>();
    private final Map<String, Server.Entry> checkedEntries = new HashMap<>();
    private volatile boolean cancelled;
    private boolean reserved;
    private long nextCheck;

    BackupRelease(Gallery gallery, String album) {
        g = gallery;
        path = album;
        key = g.prefs.getString(Backup.TARGET, "");
        source = source();
        name = name();
    }

    private String source() {
        return Backup.source(g.prefs, path);
    }

    private String name() {
        return g.prefs.getString("albumName:" + path, new File(path).getName());
    }

    private boolean current() {
        return !cancelled && key.equals(g.prefs.getString(Backup.TARGET, null))
                && source.equals(source()) && name.equals(name()) && Backup.albums(g.prefs).contains(path)
                && g.prefs.getInt(Backup.MODE, Backup.AUTO) == Backup.AUTO;
    }

    void start() {
        if (!current() || BackupAlbums.conflicts(g.prefs).contains(path) || BackupJob.releasing != null) {
            g.toast(tr(R.string.ui_wait_for_the_current_task_to));
            return;
        }
        if (!Backup.allowManual(g)) return;
        g.release = this;
        // 只有原件才能用于删除前的比较，避免把脱敏后的照片当成完整副本。
        if (!MediaManagement.originalAllowed(g)) {
            g.requestPermissions(new String[]{android.Manifest.permission.ACCESS_MEDIA_LOCATION}, LOCATION);
            return;
        }
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, tr(R.string.ui_check_server_copies));
        var status = g.label(tr(R.string.ui_connecting), 15, false);
        g.pad(status, 18, 16);
        body.addView(status);
        dialog.setOnCancelListener(d -> finish());
        g.showScrollable(dialog, body);
        g.io.execute(() -> {
            boolean success = false;
            try {
                verify(status);
                success = true;
            } catch (Exception unavailable) {
                // 无法确认内容时，保留本机文件。
            }
            boolean checked = success;
            g.runOnUiThread(() -> {
                if (cancelled) return;
                dialog.dismiss();
                if (!checked || !current()) fail(tr(R.string.ui_could_not_verify_backup_local_files));
                else if (verified.isEmpty()) fail(tr(R.string.ui_no_backed_up_files_to_remove));
                else confirm();
            });
        });
    }

    private synchronized boolean interrupted() {
        if (cancelled) return true;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now < nextCheck) return false;
        if (!Backup.manualNetwork(g) || !current()) return true;
        nextCheck = now + 500;
        return false;
    }

    private void verify(android.widget.TextView status) throws Exception {
        try (var db = new BackupIndex(g); var target = new BackupTarget(g, key)) {
            var copies = db.read(source);
            var items = Media.read(g.getContentResolver(), "external", null, path);
            var versions = new HashMap<String, String>();
            for (String volume : MediaStore.getExternalVolumeNames(g))
                versions.put(volume, MediaStore.getVersion(g, volume));
            var limits = new NetworkConcurrency.Transfer(g.prefs);
            var folder = target.open(name, false);
            var candidates = new ArrayList<Media>();
            for (var item : items) {
                if (interrupted()) throw new InterruptedIOException();
                var copy = copies.get(item.uri.toString());
                var entry = folder.entry(item.name);
                if (matches(copy, item) && copy.volumeVersion().equals(versions.get(MediaStore.getVolumeName(item.uri)))
                        && entry != null && !entry.directory() && entry.size() == item.size) candidates.add(item);
            }

            // 最多两份同时逐字节核验。仅由调度线程按原顺序登记完整匹配项。
            byte[][] local = new byte[2][65536], remote = new byte[2][65536];
            long next = 0;
            for (int start = 0; start < candidates.size() && verified.size() < LIMIT;) {
                if (interrupted()) throw new InterruptedIOException();
                if (System.nanoTime() >= next) {
                    String text = tr(R.string.ui_checking) + (start + 1) + " / " + candidates.size();
                    g.runOnUiThread(() -> status.setText(text));
                    next = System.nanoTime() + 250_000_000L;
                }
                int first = start;
                int width = Math.min(2, Math.min(limits.files(folder.server(), false), TransferBatch.width(candidates, first)));
                int count = Math.min(LIMIT - verified.size(), TransferBatch.queueSize(candidates, first, width));
                boolean[] matched = new boolean[count];
                var batch = new TransferBatch(Math.min(width, count), limits, this::interrupted, false,
                        (sum, slot, percent, values) -> {}).queued(count);
                batch.run(candidates, first, (i, read, bytes) -> {
                    var item = candidates.get(i);
                    var copy = copies.get(item.uri.toString());
                    try (var original = VaultStore.original(g.getContentResolver(), item.uri);
                         var a = original.createInputStream();
                         var b = folder.openRead(copy, read)) {
                        matched[i - first] = identical(a, b, local[read.worker], remote[read.worker], item.size);
                    }
                });
                for (int i = 0; i < count; i++) {
                    if (!matched[i]) continue;
                    var item = candidates.get(first + i);
                    verified.add(copies.get(item.uri.toString()));
                    checkedEntries.put(item.name, folder.entry(item.name));
                }
                start += count;
            }
        }
    }

    private boolean matches(BackupIndex.Copy copy, Media item) {
        return copy != null && !item.trash && item.size > 0 && copy.size() == item.size
                && copy.generation() == item.modified && copy.name().equals(item.name);
    }

    // 两端流的单次读取长度可能不同，按实际读到的本机字节数对齐比较。
    private boolean identical(InputStream a, InputStream b, byte[] local, byte[] remote, long size)
            throws IOException {
        long total = 0;
        while (!interrupted()) {
            int n = a.read(local);
            if (n < 0) return total == size && b.read() == -1;
            int used = 0;
            while (used < n) {
                int count = b.read(remote, used, n - used);
                if (count <= 0) return false;
                used += count;
            }
            for (int i = 0; i < n; i++) if (local[i] != remote[i]) return false;
            total += n;
        }
        throw new InterruptedIOException();
    }

    private void confirm() {
        long bytes = verified.stream().mapToLong(BackupIndex.Copy::size).sum();
        String text = tr(R.string.ui_checked, name, verified.size(), Formatter.formatFileSize(AppLanguage.context(), bytes));
        if (verified.size() == LIMIT) text += tr(R.string.ui_release_batch_limit);
        g.dangerPrompt(tr(R.string.ui_free_up_backed_up_space), g.label(text, 16, false), tr(R.string.ui_delete_permanently), () -> {
            if (!current() || BackupAlbums.conflicts(g.prefs).contains(path) || BackupJob.releasing != null) fail(tr(R.string.ui_album_status_changed_try_again));
            else {
                reserved = true;
                BackupJob.reserve(path, this::prepare);
            }
            return true;
        }, this::finish);
    }

    // 在系统删除请求发出前持久化移除关联，即使进程被回收也不会连带删除服务器文件。
    private void prepare() {
        try (var db = new BackupIndex(g); var target = new BackupTarget(g, key)) {
            if (!current() || !Backup.manualNetwork(g)) throw new IOException();
            var folder = target.open(name, false);
            var versions = new HashMap<String, String>();
            for (String volume : MediaStore.getExternalVolumeNames(g))
                versions.put(volume, MediaStore.getVersion(g, volume));
            var items = new HashMap<String, Media>();
            for (var item : Media.read(g.getContentResolver(), "external", null, path))
                items.put(item.uri.toString(), item);
            var uris = new ArrayList<Uri>();
            for (var copy : verified) {
                var item = items.get(copy.uri());
                if (item == null || !matches(copy, item)
                        || !copy.volumeVersion().equals(versions.get(MediaStore.getVolumeName(item.uri)))
                        || !checkedEntries.get(item.name).equals(folder.entry(item.name))) throw new IOException();
                uris.add(item.uri);
            }
            PendingIntent request = MediaStore.createDeleteRequest(g.getContentResolver(), uris);
            db.release(source, verified, checkedEntries);
            g.runOnUiThread(() -> submit(request));
        } catch (Exception failure) {
            g.runOnUiThread(() -> fail(tr(R.string.ui_cannot_confirm_local_files_try_again)));
        }
    }

    private void submit(PendingIntent request) {
        if (cancelled) {
            BackupJob.cancelRelease(g, source, verified);
            return;
        }
        try {
            if (!current()) throw new IOException();
            g.startIntentSenderForResult(request.getIntentSender(), REQUEST, null, 0, 0, 0);
        } catch (Exception failure) {
            BackupJob.cancelRelease(g, source, verified);
            fail(tr(R.string.ui_could_not_request_deletion));
        }
    }

    private void fail(String message) {
        if (!cancelled) g.toast(message);
        finish();
    }

    void result(boolean deleted) {
        if (!deleted) BackupJob.cancelRelease(g, source, verified);
        finish();
    }

    void finish() {
        if (cancelled) return;
        cancelled = true;
        g.release = null;
        if (reserved) {
            // 用户取消系统删除时，需要重新登记仍在本机的文件。
            g.prefs.edit().remove(Backup.STATUS + path).apply();
            BackupJob.releasing = null;
            BackupJob.request(g);
        }
    }
}
