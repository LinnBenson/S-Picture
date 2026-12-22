package io.todu.spicture;

import android.content.*;
import android.content.pm.PackageManager;
import android.net.*;
import android.os.*;
import android.provider.MediaStore;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 每次从媒体库和已发布的记录计算差集，不依赖前台相册的排序、刷新或选择状态。 */
final class BackupSync {
    private final Context context;
    private final SharedPreferences prefs;
    private final BooleanSupplier cancelled;
    private final Map<String, String> versions = new HashMap<>();
    private final ConnectivityManager network;
    private BackupTarget target;
    private BackupIndex index;
    private long started, transferred, lastReport;
    private final NetworkConcurrency.Transfer limits;
    private volatile long nextCheck;
    private volatile boolean blocked;
    private final int mode;
    private int saved, replaced, skipped, unknown, renamed, deleted, downloaded, failed;
    private final Set<String> errors = new LinkedHashSet<>();

    BackupSync(Context context, BooleanSupplier cancelled) {
        this.context = context;
        this.cancelled = cancelled;
        prefs = Backup.prefs(context);
        limits = new NetworkConcurrency.Transfer(prefs);
        mode = prefs.getInt(Backup.MODE, Backup.AUTO);
        network = context.getSystemService(ConnectivityManager.class);
    }

    private boolean stopped() {
        return cancelled.getAsBoolean() || !Objects.equals(target.data, prefs.getString(target.key, null));
    }

    private boolean permitted() {
        if (prefs.getBoolean(Backup.MOBILE, false)) return true;
        var caps = network.getNetworkCapabilities(network.getActiveNetwork());
        return caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    private boolean granted(String permission) {
        return context.checkSelfPermission("android.permission." + permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasAccess() {
        return Build.VERSION.SDK_INT < 33 ? granted("READ_EXTERNAL_STORAGE")
                : granted("READ_MEDIA_IMAGES") || granted("READ_MEDIA_VIDEO")
                || Build.VERSION.SDK_INT >= 34 && granted("READ_MEDIA_VISUAL_USER_SELECTED");
    }

    private boolean fullAccess() {
        return Build.VERSION.SDK_INT < 33 ? granted("READ_EXTERNAL_STORAGE")
                : granted("READ_MEDIA_IMAGES") && granted("READ_MEDIA_VIDEO");
    }

    boolean run() throws Exception {
        if (!Backup.enabled(prefs) || cancelled.getAsBoolean()) return false;
        if (!permitted()) return true;
        var albums = Backup.albums(prefs);
        String session = prefs.getString(Backup.SESSION, "");
        String key = prefs.getString(Backup.TARGET, "");
        if (!prefs.contains(key) || !prefs.contains(AlbumPasswords.slot(key)) || !hasAccess()) {
            var edit = prefs.edit().remove(Backup.MODE);
            for (String path : albums) edit.putInt(Backup.STATUS + path, Backup.ERROR);
            edit.apply();
            Backup.message(prefs, !hasAccess() ? "请允许访问照片和视频" : "请检查目标相册并保存登录信息", true);
            return false;
        }
        for (String volume : MediaStore.getExternalVolumeNames(context))
            versions.put(volume, MediaStore.getVersion(context, volume));
        started = SystemClock.elapsedRealtime();
        try (var db = new BackupIndex(context, session); var remote = new BackupTarget(context, key)) {
            index = db;
            target = remote;
            for (String path : albums) {
                if (path.equals(BackupJob.releasing)) continue;
                if (stopped()) return false;
                int before = failed + unknown;
                Backup.progress = null;
                try {
                    sync(path, session + ":" + prefs.getString("backupSource:" + path, ""));
                } catch (Exception unavailable) {
                    errors.add("目录或连接失败");
                    failed++;
                }
                if (stopped()) return false;
                prefs.edit().putInt(Backup.STATUS + path, failed + unknown == before ? Backup.DONE : Backup.ERROR).apply();
            }
        }
        if (cancelled.getAsBoolean()) return false;
        Backup.progress = null;
        if (saved + skipped + unknown + renamed + deleted + downloaded + failed > 0 || mode != Backup.AUTO) {
            StringJoiner summary = new StringJoiner(" · ");
            if (mode == Backup.MERGE) summary.add(failed + unknown == 0 ? "相册同步完成" : "相册同步未完成");
            if (mode == Backup.CHECK && saved == 0 && failed + unknown == 0) summary.add("检查完成，无需补传");
            if (downloaded > 0) summary.add("已下载 " + downloaded + " 项");
            if (saved > 0) summary.add("已上传 " + saved + " 项");
            if (replaced > 0) summary.add("同名覆盖 " + replaced + " 项");
            if (unknown > 0) summary.add("无法获取大小，已跳过 " + unknown + " 项");
            if (skipped > 0) summary.add("跳过同名 " + skipped + " 项");
            if (renamed > 0) summary.add("已改名 " + renamed + " 项");
            if (deleted > 0) summary.add("已删除 " + deleted + " 项");
            if (failed > 0) summary.add(String.join("、", errors) + "，将重试");
            Backup.message(prefs, summary.toString(), failed + unknown > 0);
        }
        if (mode != Backup.AUTO && failed == 0 && !cancelled.getAsBoolean())
            prefs.edit().remove(Backup.MODE).apply();
        return failed > 0;
    }

    private void sync(String path, String source) throws Exception {
        var items = Media.read(context.getContentResolver(), "external", null, path);
        String resume = prefs.getString(Backup.RESUME + path, null);
        var copies = index.read(source);
        if (resume != null) {
            var baseline = BackupChanges.plan(items, new HashMap<>(copies), this::version);
            var obsolete = new ArrayList<>(baseline.missing());
            for (var item : baseline.uploads()) {
                var old = baseline.originals().get(item.uri.toString());
                if (old != null && !old.name().equals(item.name)) obsolete.add(old);
            }
            index.forget(source, obsolete);
            for (var old : obsolete) copies.remove(old.uri());
            if (!cancelled.getAsBoolean() && resume.equals(prefs.getString(Backup.RESUME + path, null)))
                prefs.edit().remove(Backup.RESUME + path).apply();
        }
        String name = prefs.getString("albumName:" + path, new File(path).getName());
        String slot = "backupFolder:" + source;
        String previous = prefs.getString(slot, null);
        if (!permitted() || stopped()) throw new InterruptedIOException();
        if (previous != null && !previous.equals(name)) {
            prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
            target.rename(previous, name);
            renamed++;
            prefs.edit().putString(slot, name).apply();
        }
        if (mode != Backup.AUTO) {
            prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
            var folder = target.open(name);
            prefs.edit().putString(slot, name).apply();
            reconcile(folder, items, path, source, copies);
            return;
        }
        var plan = BackupChanges.plan(items, copies, this::version);
        var changes = plan.uploads();
        var removed = new ArrayList<BackupIndex.Copy>();
        for (var old : plan.missing()) {
            if (plan.live().contains(old.name())) index.remove(source, old);
            else if (gone(old)) removed.add(old);
        }
        if (changes.isEmpty() && removed.isEmpty()) return;
        if (stopped() || !permitted()) throw new InterruptedIOException();
        prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
        var folder = target.open(name);
        prefs.edit().putString(slot, name).apply();
        for (var old : removed) {
            if (stopped() || !permitted()) throw new InterruptedIOException();
            try {
                folder.delete(old);
                index.remove(source, old);
                deleted++;
            } catch (Exception unavailable) {
                errors.add("删除失败");
                failed++;
            }
        }
        skipExisting(folder, plan, source);
        upload(folder, plan, source, changes.size());
    }

    // 先按远端清单过滤，再分配传输通道，不打开同名文件的本机输入流。
    private void skipExisting(BackupTarget.Folder folder, BackupChanges plan, String source) {
        var existing = new ArrayList<Media>();
        plan.uploads().removeIf(item -> {
            var entry = folder.entry(item.name);
            if (entry == null || entry.directory()) return false;
            if (entry.size() < 0) {
                unknown++;
                return true;
            }
            var old = plan.originals().get(item.uri.toString());
            if (entry.size() != item.size || old != null && old.edited(item, version(item))) return false;
            existing.add(item);
            return true;
        });
        index.remember(source, existing, this::version);
        skipped += existing.size();
    }

    private void upload(BackupTarget.Folder folder, BackupChanges plan, String source, int total)
            throws Exception {
        try {
            batches(folder, plan.uploads(), plan, source, null, null, 0, total);
        } finally {
            folder.writer.closeExtras();
        }
    }

    // 仅独立文件并行。改名会修改远端目录清单，必须等前一组的读写全部结束。
    private int width(BackupTarget.Folder folder, List<Media> items, int first, BackupChanges plan) {
        int count = Math.min(TransferBatch.width(items, first), limits.files(plan != null && folder.sftp()));
        if (plan == null) return count;
        for (int i = 0; i < count; i++) {
            var item = items.get(first + i);
            var old = plan.originals().get(item.uri.toString());
            if (old != null && !old.name().equals(item.name)) {
                count = Math.max(1, i);
                break;
            }
        }
        return count > 1 ? folder.writer.prepareBatch(count) : 1;
    }

    // 每个槽只写自己的结果。发布后立即记账，避免系统中断整组时漏记已完成项。
    private void batches(BackupTarget.Folder folder, List<Media> items, BackupChanges plan,
            String source, String path, String volume, int offset, int total) throws Exception {
        boolean upload = plan != null;
        for (int start = 0; start < items.size();) {
            if (interrupted()) throw new InterruptedIOException();
            int first = start;
            int count = width(folder, items, first, plan);
            var failures = new String[count];
            var moved = new boolean[count];
            var batch = new TransferBatch(count, limits, this::interrupted, false,
                    (sum, slot, percent) -> report(offset + first, total, sum, slot, count, items, first));
            batch.run(items, first, (i, read, bytes) -> {
                int slot = i - first;
                Media item = items.get(i);
                boolean smb = upload && folder.writer.smbTarget();
                bytes.network(smb, false, read::abort);
                if (smb) bytes.localSmb(count, limits.smbUpload());
                try {
                    if (item.size <= 0) throw new IOException();
                    if (upload) {
                        var old = plan.originals().get(item.uri.toString());
                        moved[slot] = publish(folder, item, old, plan.live(), bytes, slot);
                        index.save(source, item, version(item));
                    } else {
                        Uri uri = folder.download(item, path, volume, bytes, read);
                        rememberDownload(uri, item, source);
                    }
                } catch (Exception failure) {
                    failures[slot] = !upload ? "下载失败" : folder.hasFile(item) ? "覆盖失败" : "上传或改名失败";
                }
            });
            for (int slot = 0; slot < count; slot++) {
                Media item = items.get(first + slot);
                if (failures[slot] != null) {
                    errors.add(failures[slot]);
                    failed++;
                    continue;
                }
                if (upload) {
                    if (moved[slot]) {
                        renamed++;
                        continue;
                    }
                    saved++;
                    if (folder.hasFile(item)) replaced++;
                } else {
                    downloaded++;
                }
                transferred += item.size;
            }
            start += count;
        }
    }

    // 主动检查以远端实际列表为准。合并按开始时的两份清单取并集，不触发删除或改名。
    private void reconcile(BackupTarget.Folder folder, List<Media> items, String path, String source,
            Map<String, BackupIndex.Copy> copies) throws Exception {
        boolean merge = mode == Backup.MERGE;
        // 主动检查以远端目录为准，服务器缺失或字节数不符时，本地成功记录不能阻止补传。
        if (!copies.isEmpty()) {
            for (var item : items) {
                if (item.trash) continue;
                var entry = folder.entry(item.name);
                if (entry == null || entry.directory() || entry.size() != item.size)
                    copies.remove(item.uri.toString());
            }
        }
        var plan = BackupChanges.plan(items, copies, this::version);
        skipExisting(folder, plan, source);
        List<Media> incoming = merge ? folder.remoteOnly(plan.live()) : List.of();
        if (merge) {
            int count = incoming.size();
            incoming.removeIf(item -> item.size < 0);
            unknown += count - incoming.size();
        }
        int total = plan.uploads().size() + incoming.size();
        upload(folder, plan, source, total);
        if (incoming.isEmpty()) return;
        String volume = prefs.getString("backupVolume:" + path, items.isEmpty()
                ? MediaStore.VOLUME_EXTERNAL_PRIMARY : MediaStore.getVolumeName(items.get(0).uri));
        if (!versions.containsKey(volume)) throw new IOException();
        batches(folder, incoming, null, source, path, volume, plan.uploads().size(), total);
    }

    // 记住系统实际发布的媒体地址和代次，写回引起的媒体事件不应再次上传同一份文件。
    private void rememberDownload(Uri uri, Media remote, String source) throws IOException {
        try (var row = context.getContentResolver().query(uri,
                new String[]{"_display_name", "generation_modified", "date_modified"}, null, null, null)) {
            if (row == null || !row.moveToFirst()) throw new IOException();
            // 同步期间本机可能新增同名文件，系统自动编号的副本不能继续参与下一轮合并。
            if (!remote.name.equals(row.getString(0))) {
                context.getContentResolver().delete(uri, null, null);
                throw new IOException();
            }
            remote.uri = uri;
            remote.modified = row.getLong(1);
            remote.fileModified = row.getLong(2);
            index.save(source, remote, version(remote));
        }
    }

    private String version(Media item) {
        return versions.getOrDefault(MediaStore.getVolumeName(item.uri), "");
    }

    // 相册缺项也可能是移动、挂载变化或权限收回。只处理已入回收站或确实消失的原记录。
    private boolean gone(BackupIndex.Copy old) {
        Uri uri = Uri.parse(old.uri());
        String volume = MediaStore.getVolumeName(uri);
        if (old.volumeVersion().isEmpty() || !old.volumeVersion().equals(versions.get(volume))) return false;
        Bundle args = new Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        try (var row = context.getContentResolver().query(uri,
                new String[]{"is_trashed", "is_pending"}, args, null)) {
            if (row == null) return false;
            if (row.moveToFirst()) return row.getInt(0) != 0 && row.getInt(1) == 0;
            // 部分授权时，缺少的记录可能只是用户取消了访问权限。
            return fullAccess() && MediaStore.getExternalVolumeNames(context).contains(volume)
                    && old.volumeVersion().equals(MediaStore.getVersion(context, volume));
        }
    }

    private boolean publish(BackupTarget.Folder folder, Media item, BackupIndex.Copy old,
            Set<String> live, TransferBytes bytes, int slot) throws Exception {
        boolean moved = mode == Backup.AUTO && old != null && !old.name().equals(item.name) && !live.contains(old.name())
                && old.volumeVersion().equals(version(item));
        if (moved && !old.edited(item, version(item)) && folder.rename(old, item)) return true;
        folder.upload(item, bytes, slot);
        if (moved && !old.name().equalsIgnoreCase(item.name) && !stopped()) folder.delete(old);
        return false;
    }

    // 所有槽共享一次网络状态读取，避免每个数据块跨进程查询。
    private boolean interrupted() {
        if (cancelled.getAsBoolean() || blocked) return true;
        long now = SystemClock.elapsedRealtime();
        if (now >= nextCheck) {
            nextCheck = now + 500;
            blocked = stopped() || !permitted();
        }
        return blocked;
    }

    private void report(int base, int total, int sum, int slot, int count, List<Media> items, int first) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastReport < 500 || cancelled.getAsBoolean()) return;
        lastReport = now;
        long size = 0;
        for (int i = 0; i < count; i++) size += items.get(first + i).size;
        double bytes = transferred + size * (sum / (100d * count));
        double rate = bytes * 1000d / Math.max(1, now - started) / 1048576;
        Backup.progress = new Backup.Progress((int) ((100L * base + sum) / total),
                String.format(Locale.CHINA, "%d / %d  ·  %.1f MB/s", base + slot + 1, total, rate));
    }
}
