package io.todu.spicture;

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
        if (!current() || BackupJob.releasing != null) {
            g.toast("请等当前任务结束后再试");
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
        var body = g.sheetBody(dialog, "核对服务器副本");
        var status = g.label("正在连接…", 15, false);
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
                if (!checked || !current()) fail("无法核对备份，未删除本机文件");
                else if (verified.isEmpty()) fail("没有可释放的已备份文件");
                else confirm();
            });
        });
    }

    private boolean interrupted() {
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
            byte[] local = new byte[65536], remote = new byte[65536];
            long next = 0;
            for (int i = 0; i < items.size() && verified.size() < LIMIT; i++) {
                if (interrupted()) throw new InterruptedIOException();
                var item = items.get(i);
                var copy = copies.get(item.uri.toString());
                var entry = folder.entry(item.name);
                if (!matches(copy, item) || !copy.volumeVersion().equals(versions.get(MediaStore.getVolumeName(item.uri)))
                        || entry == null || entry.directory() || entry.size() != item.size) continue;
                if (System.nanoTime() >= next) {
                    String text = "正在核对 " + (i + 1) + " / " + items.size();
                    g.runOnUiThread(() -> status.setText(text));
                    next = System.nanoTime() + 250_000_000L;
                }
                var read = new TransferRead(this::interrupted, 1, limits);
                try (var original = VaultStore.original(g.getContentResolver(), item.uri);
                     var a = original.createInputStream();
                     var b = folder.openRead(copy, read)) {
                    if (identical(a, b, local, remote, item.size)) {
                        verified.add(copy);
                        checkedEntries.put(item.name, entry);
                    }
                }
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
        String text = "「" + name + "」已核对 " + verified.size() + " 项，约 "
                + Formatter.formatFileSize(g, bytes) + "。\n永久删除本机文件，保留服务器副本。";
        if (verified.size() == LIMIT) text += "\n每次最多释放 2000 项。";
        g.prompt("释放已备份空间？", g.label(text, 16, false), "彻底删除", () -> {
            if (!current() || BackupJob.releasing != null) fail("相册状态已变化，请重试");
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
            g.runOnUiThread(() -> fail("无法确认本机文件，请重试"));
        }
    }

    private void submit(PendingIntent request) {
        if (cancelled) return;
        try {
            if (!current()) throw new IOException();
            g.startIntentSenderForResult(request.getIntentSender(), REQUEST, null, 0, 0, 0);
        } catch (Exception failure) {
            BackupJob.cancelRelease(g, source, verified);
            fail("无法提交删除请求");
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
