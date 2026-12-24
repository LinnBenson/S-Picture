package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.*;
import android.content.pm.PackageManager;
import android.net.*;
import android.os.*;
import android.provider.MediaStore;

import java.io.*;
import java.util.*;

/** 每次从媒体库和已发布的记录计算差集，不依赖前台相册的排序、刷新或选择状态。 */
final class BackupSync {
    private final Context context;
    private final SharedPreferences prefs;
    private final BackupRun cancelled;
    private final Map<String, String> versions = new HashMap<>();
    private final ConnectivityManager network;
    private BackupTarget target;
    private BackupIndex index;
    private final BackupTransfers transfers;
    private volatile long nextCheck;
    private volatile boolean blocked;
    private final int mode;
    private final boolean serverFirst;
    private AlbumAccess access;
    private int awaiting;
    private int saved, replaced, skipped, unknown, renamed, deleted, downloaded, failed;
    private final Set<String> errors = new LinkedHashSet<>();

    BackupSync(Context context, BackupRun cancelled) {
        this.context = context;
        this.cancelled = cancelled;
        prefs = Backup.prefs(context);
        var limits = new NetworkConcurrency.Transfer(prefs);
        transfers = new BackupTransfers(limits, cancelled, this::interrupted);
        serverFirst = prefs.getBoolean(Backup.SERVER_FIRST, false);
        mode = prefs.getInt(Backup.MODE, Backup.AUTO);
        network = context.getSystemService(ConnectivityManager.class);
    }

    // 只把建立连接、首次列出根目录的失败交给统一退避，传输和校验错误仍独立报告。
    BackupRetry.Problem connectionProblem() {
        if (missingLogin) return new BackupRetry.Problem(tr(R.string.ui_check_the_destination_and_save_your), false);
        if (target == null || mode == Backup.RESTORE || target.connectionFailure() == null) return null;
        return BackupRetry.describe(target.connectionFailure());
    }

    boolean connected() {
        return target != null && target.connected();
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

    private static final String LAST_SCAN = "backupLastScan";
    private final Map<String, String> completed = new HashMap<>();
    private boolean scan, missingLogin;

    static boolean due(SharedPreferences prefs) {
        long elapsed = System.currentTimeMillis() - prefs.getLong(LAST_SCAN, 0);
        return elapsed < 0 || elapsed >= 45 * 60_000L;
    }

    // 目录时间只在成功后推进，失败或暂停的目录留给下一轮重试。
    private void finishScan() throws Exception {
        if (stopped() || (!scan && completed.isEmpty())) return;
        if (completed.isEmpty()) {
            if (failed == 0) prefs.edit().putLong(LAST_SCAN, System.currentTimeMillis()).apply();
            return;
        }
        target.refreshTimes();
        var times = target.directories();
        if (stopped()) return;
        var edit = prefs.edit();
        completed.forEach((source, name) -> {
            long time = times.getOrDefault(name, 0L);
            String key = "backupTime:" + source;
            if (time > 0 && (mode != Backup.CHECK || !prefs.contains(key)))
                edit.putLong(key, time);
        });
        if (scan && failed == 0) edit.putLong(LAST_SCAN, System.currentTimeMillis());
        edit.apply();
    }

    boolean run(boolean probe) throws Exception {
        if (!Backup.enabled(prefs) || cancelled.getAsBoolean()) return false;
        if (!permitted()) return true;
        var albums = Backup.albums(prefs);
        String session = prefs.getString(Backup.SESSION, "");
        String key = prefs.getString(Backup.TARGET, "");
        boolean mediaAccess = hasAccess();
        boolean vault = VaultBackup.enabled(prefs);
        if (vault && !VaultBackup.allowed(context)) {
            VaultBackup.clear(prefs.edit()).apply();
            Backup.message(prefs, tr(R.string.ui_set_a_screen_lock_and_album), true);
            vault = false;
            if (!Backup.enabled(prefs)) return false;
        }
        boolean noLogin = !prefs.contains(key) || !prefs.contains(AlbumPasswords.slot(key));
        if (noLogin && mode != Backup.RESTORE) {
            // 登录信息缺失时不反复唤醒或尝试登录，等待用户保存凭据。
            prefs.edit().remove(Backup.MODE).apply();
            missingLogin = Backup.enabled(prefs);
            if (!missingLogin) Backup.message(prefs, tr(R.string.ui_check_the_destination_and_save_your), true);
            return false;
        }
        if (noLogin || !mediaAccess && (!vault || mode == Backup.RESTORE)) {
            var edit = prefs.edit().remove(Backup.MODE).remove(BackupRestore.PATH);
            if (vault && mode != Backup.RESTORE) edit.putInt(VaultBackup.STATUS, Backup.ERROR);
            if (mode == Backup.RESTORE) albums = Set.of(prefs.getString(BackupRestore.PATH, ""));
            for (String path : albums) edit.putInt(Backup.STATUS + path, Backup.ERROR);
            edit.apply();
            Backup.message(prefs, !mediaAccess ? tr(R.string.ui_allow_access_to_photos_and_videos) : tr(R.string.ui_check_the_destination_and_save_your), true);
            return false;
        }
        scan = mode != Backup.AUTO || due(prefs);
        boolean discover = mediaAccess && (mode == Backup.MERGE || mode == Backup.AUTO && scan && Backup.discover(prefs));
        // 仅备份加密相册时不访问公共媒体库，也不打开普通备份索引。
        boolean ordinary = mediaAccess && (discover || !albums.isEmpty() || mode == Backup.RESTORE);
        if (ordinary) {
            for (String volume : MediaStore.getExternalVolumeNames(context))
                versions.put(volume, MediaStore.getVersion(context, volume));
        }
        try (var db = ordinary ? new BackupIndex(context, session) : null;
             var remote = new BackupTarget(context, key, cancelled)) {
            index = db;
            target = remote;
            if (mode == Backup.RESTORE) return restoreReleased();
            if (stopped()) return false;
            // CHECK 对应“立即备份”，与自动备份、同步共用清理逻辑。恢复流程已在上方返回。
            target.enableCleanup();
            // 重试时即使媒体没有新变化，也必须实际读到目标才能解除连接提醒。
            if (prefs.contains(BackupRetry.COUNT)) {
                try {
                    target.directories();
                } catch (Exception unavailable) {
                    return !stopped();
                }
            }
            if (vault && (scan || prefs.contains(VaultBackup.DIRTY)
                    || prefs.getInt(VaultBackup.STATUS, Backup.WAIT) != Backup.DONE)) {
                syncVault();
                if (stopped()) return false;
                if (target.connectionFailure() != null) return true;
            }
            if (!mediaAccess) {
                if (!albums.isEmpty() || mode == Backup.MERGE) {
                    for (String path : albums) prefs.edit().putInt(Backup.STATUS + path, Backup.ERROR).apply();
                    Backup.message(prefs, tr(R.string.ui_regular_albums_need_photo_and_video), true);
                }
                albums = Set.of();
            }
            try {
                if (discover)
                    albums = BackupAlbums.discover(context, target, cancelled);
                else if (scan && !albums.isEmpty()) target.directories();
            } catch (Exception unavailable) {
                if (stopped()) return false;
                if (target.connectionFailure() != null) return true;
                var edit = prefs.edit();
                for (String path : albums) edit.putInt(Backup.STATUS + path, Backup.ERROR);
                edit.apply();
                Backup.message(prefs, tr(R.string.ui_cannot_read_backup_folder_try_again), true);
                return true;
            }
            if (probe && !scan) return false;
            BackupMedia local = albums.isEmpty() || probe || !fullAccess() ? null : new BackupMedia(context, albums, versions, cancelled);
            boolean reserved = false;
            for (String path : albums) {
                if (path.equals(BackupJob.releasing)) {
                    reserved = true;
                    continue;
                }
                if (stopped()) return false;
                int before = failed + unknown;
                Backup.progress = null;
                try {
                    String source = Backup.source(prefs, path);
                    boolean importing = prefs.getBoolean("backupImport:" + source, false);
                    String name = BackupAlbums.name(prefs, path);
                    boolean versionsOnly = false;
                    // 原地编辑不一定更新目录时间。定时核对版本，命中变化后才查询本机媒体。
                    if (!importing && mode == Backup.AUTO && (probe || local != null && !local.changed(path))) {
                        if (!scan) continue;
                        Long time = target.directories().get(name);
                        long previous = prefs.getLong("backupTime:" + source, 0);
                        versionsOnly = time != null && (previous == 0 || time <= previous);
                    }
                    int writes = saved + renamed + deleted;
                    if (versionsOnly) {
                        if (!checkRemoteEdits(path, source, name)) {
                            completed.put(source, name);
                            continue;
                        }
                    } else sync(path, source, name, importing);
                    if (importing && mode != Backup.CHECK && before == failed + unknown && !stopped())
                        prefs.edit().remove("backupImport:" + source).apply();
                    if (writes != saved + renamed + deleted) target.markWritten(name);
                    if (before == failed + unknown && (scan || touched))
                        completed.put(source, name);
                } catch (Exception unavailable) {
                    if (target.connectionFailure() != null) return !stopped();
                    errors.add(tr(R.string.ui_folder_or_connection_error));
                    failed++;
                }
                if (stopped()) return false;
                int status = failed + unknown != before ? Backup.ERROR
                        : BackupAccess.waiting(prefs, path) && !BackupAccess.uploadOnly(prefs, path) ? Backup.ACCESS : Backup.DONE;
                prefs.edit().putInt(Backup.STATUS + path, status).apply();
            }
            finishScan();
            if (local != null && !reserved && failed == 0 && unknown == 0 && !stopped()) local.finish();
        }
        if (cancelled.getAsBoolean()) return false;
        Backup.progress = null;
        if (saved + skipped + unknown + renamed + deleted + downloaded + failed > 0 || mode != Backup.AUTO) {
            StringJoiner summary = new StringJoiner(" · ");
            if (mode == Backup.MERGE) summary.add(failed + unknown + awaiting == 0 ? tr(R.string.ui_albums_synced) : tr(R.string.ui_album_sync_incomplete));
            if (mode == Backup.CHECK && saved + downloaded + deleted + awaiting == 0 && failed + unknown == 0) summary.add(tr(R.string.ui_check_complete_nothing_to_upload));
            if (awaiting > 0) summary.add(awaiting + tr(R.string.ui_waiting_write_suffix));
            if (downloaded > 0) summary.add(tr(R.string.ui_downloaded) + downloaded + tr(R.string.ui_item_unit));
            if (saved > 0) summary.add(tr(R.string.ui_uploaded) + saved + tr(R.string.ui_item_unit));
            if (replaced > 0) summary.add((serverFirst ? tr(R.string.ui_replaced_on_device) : tr(R.string.ui_replaced_on_server)) + replaced + tr(R.string.ui_item_unit));
            if (unknown > 0) summary.add(tr(R.string.ui_skipped_unknown_sizes) + unknown + tr(R.string.ui_item_unit));
            if (skipped > 0) summary.add(tr(R.string.ui_skipped_matching_names) + skipped + tr(R.string.ui_item_unit));
            if (renamed > 0) summary.add(tr(R.string.ui_renamed) + renamed + tr(R.string.ui_item_unit));
            if (deleted > 0) summary.add(tr(R.string.ui_deleted) + deleted + tr(R.string.ui_item_unit));
            if (failed > 0) summary.add(String.join("、", errors) + tr(R.string.ui_will_retry));
            Backup.message(prefs, summary.toString(), failed + unknown > 0);
        }
        if (mode != Backup.AUTO && failed == 0 && !cancelled.getAsBoolean()) {
            var edit = prefs.edit().remove(Backup.MODE);
            if (mode == Backup.MERGE && mediaAccess) edit.putString("backupDiscovery", session);
            edit.apply();
        }
        return failed > 0;
    }

    // 加密相册单独记录状态。失败时普通相册仍能继续，不清除传输期间产生的新变化。
    private void syncVault() {
        String change = prefs.getString(VaultBackup.DIRTY, null);
        prefs.edit().putInt(VaultBackup.STATUS, Backup.BUSY).apply();
        int before = failed;
        try {
            var vault = new VaultSync(context, target, transfers);
            try {
                vault.run(mode != Backup.CHECK);
            } finally {
                if (vault.localChanged) prefs.edit().putLong(VaultBackup.REVISION,
                        prefs.getLong(VaultBackup.REVISION, 0) + 1).apply();
            }
            saved += vault.uploaded;
            downloaded += vault.downloaded;
            deleted += vault.deleted;
            if (vault.failed > 0) {
                errors.add(tr(R.string.ui_encrypted_transfer_failed_or_file_sizes));
                failed += vault.failed;
            }
        } catch (Exception error) {
            if (stopped() || target.connectionFailure() != null) return;
            failed++;
            errors.add(tr(R.string.ui_encrypted_backup_failed_check_the_connection));
        }
        if (!stopped()) VaultBackup.finish(prefs, change, before == failed);
    }

    // 恢复只读目标相册，不做上传、改名、删除，也不推进服务器扫描时间。
    private boolean restoreReleased() {
        String path = prefs.getString(BackupRestore.PATH, null);
        if (stopped()) return false;
        if (path == null || !Backup.albums(prefs).contains(path)) {
            prefs.edit().remove(Backup.MODE).remove(BackupRestore.PATH).apply();
            return false;
        }
        String source = Backup.source(prefs, path);
        prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
        int unavailable = 0;
        String stage = tr(R.string.ui_cannot_read_space_saving_records);
        try {
            var records = index.releasedSummary(source).get(source);
            if (records != null) {
                String name = prefs.getString("backupFolder:" + source, BackupAlbums.name(prefs, path));
                stage = tr(R.string.ui_cannot_open_server_backup_folder);
                var folder = target.open(name, false);
                stage = tr(R.string.ui_cannot_verify_space_saving_records);
                var names = new HashSet<String>();
                index.collectReleased(source, folder, names);
                unavailable = (int) records.count() - names.size();
                stage = tr(R.string.ui_cannot_read_local_album);
                var items = Media.read(context.getContentResolver(), "external", null, path, cancelled);
                for (var item : items) if (!item.trash && names.remove(item.name)) skipped++;
                var incoming = folder.released(names);
                unavailable += names.size() - incoming.size();
                stage = tr(R.string.ui_cannot_write_to_original_location);
                download(incoming, folder, items, path, source, 0, Map.of());
            }
        } catch (Exception failure) {
            if (stopped()) return false;
            errors.add(target.connectionFailure() == null ? Objects.requireNonNullElse(downloadError(failure), stage)
                    : BackupRetry.describe(target.connectionFailure()).hint());
            failed++;
        }
        if (stopped()) return false;
        var message = new StringJoiner(" · ");
        if (downloaded > 0) message.add(tr(R.string.ui_restored) + downloaded + tr(R.string.ui_item_unit));
        if (skipped > 0) message.add(tr(R.string.ui_already_on_device) + skipped + tr(R.string.ui_item_unit));
        if (unavailable > 0) message.add(tr(R.string.ui_changed_or_missing_on_server) + unavailable + tr(R.string.ui_item_unit));
        if (awaiting > 0) message.add(awaiting + tr(R.string.ui_waiting_write_suffix));
        if (failed > 0) message.add(failed + tr(R.string.ui_not_restored));
        for (String reason : errors) message.add(reason);
        if (message.length() == 0) message.add(tr(R.string.ui_nothing_to_restore));
        boolean error = failed + unavailable + awaiting > 0;
        prefs.edit().remove(Backup.MODE).remove(BackupRestore.PATH)
                .putInt(Backup.STATUS + path, error ? Backup.ERROR : Backup.DONE).apply();
        Backup.message(prefs, message.toString(), error);
        return false;
    }

    // 消息仅显示可操作的原因，不把服务器地址、文件名或底层异常写入消息箱。
    private static boolean denied(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SecurityException || cause instanceof java.nio.file.AccessDeniedException
                    || cause instanceof android.system.ErrnoException e
                    && (e.errno == android.system.OsConstants.EACCES || e.errno == android.system.OsConstants.EPERM))
                return true;
        }
        return false;
    }

    private static String downloadError(Exception error) {
        if (denied(error)) return tr(R.string.ui_write_access_required);
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.nio.file.FileAlreadyExistsException) return tr(R.string.ui_local_file_with_the_same_name);
            if (cause instanceof java.util.concurrent.TimeoutException) return tr(R.string.ui_media_scan_timed_out_refresh_the);
            if (cause instanceof java.net.SocketTimeoutException) return tr(R.string.ui_server_timed_out);
            if (cause instanceof java.net.SocketException || cause instanceof java.net.UnknownHostException)
                return tr(R.string.ui_cannot_connect_to_server);
            if (cause instanceof android.system.ErrnoException e && e.errno == android.system.OsConstants.ENOSPC)
                return tr(R.string.ui_not_enough_local_storage);
            if (cause instanceof RemoteActions.Changed) return tr(R.string.ui_server_file_changed);
        }
        return null;
    }

    private boolean touched;

    // 仅检查已关联且仍同名的原件。增删与改名继续沿用原来的同步流程。
    private boolean checkRemoteEdits(String path, String source, String name) throws Exception {
        if (stopped()) return false;
        if (!permitted()) throw new InterruptedIOException();
        var folder = target.open(name, false);
        if (!index.hasCopies(source)) return false;
        var copies = index.read(source, folder);
        if (copies.isEmpty() || stopped()) return false;
        var items = Media.read(context.getContentResolver(), "external", null, path, cancelled);
        items.removeIf(item -> {
            var copy = copies.get(item.uri.toString());
            return copy == null || !copy.name().equals(item.name);
        });
        if (items.isEmpty()) return false;
        prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
        transfer(folder, BackupChanges.plan(items, copies, this::version, folder), items, path, source, false);
        return true;
    }

    private void sync(String path, String source, String name, boolean importing) throws Exception {
        touched = false;
        var items = Media.read(context.getContentResolver(), "external", null, path, cancelled);
        String resume = prefs.getString(Backup.RESUME + path, null);
        var copies = index.read(source);
        if (resume != null) {
            var baseline = BackupChanges.plan(items, new HashMap<>(copies), this::version, null);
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
        String slot = "backupFolder:" + source;
        String previous = prefs.getString(slot, null);
        if (!permitted() || stopped()) throw new InterruptedIOException();
        if (previous != null && !previous.equals(name)) {
            prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
            target.rename(previous, name);
            touched = true;
            renamed++;
            prefs.edit().putString(slot, name).apply();
        }
        if (mode != Backup.AUTO || importing) {
            prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
            var folder = target.open(name);
            prefs.edit().putString(slot, name).apply();
            touched = true;
            reconcile(folder, items, path, source, copies, mode != Backup.CHECK);
            return;
        }
        // 定时检查还需用同一批记录比对服务器，避免再次扫描数据库。
        var plan = BackupChanges.plan(items, scan ? new HashMap<>(copies) : copies, this::version, null);
        var changes = plan.uploads();
        var removed = new ArrayList<BackupIndex.Copy>();
        for (var old : plan.missing()) {
            if (stopped()) throw new InterruptedIOException();
            if (plan.live().contains(old.name())) index.remove(source, old);
            else if (gone(old)) removed.add(old);
        }
        if (!scan && !touched && changes.isEmpty() && removed.isEmpty()) return;
        long baseline = prefs.getLong("backupTime:" + source, 0);
        if (stopped()) throw new InterruptedIOException();
        var times = target.directories();
        boolean newer = baseline > 0 && times.getOrDefault(name, 0L) > baseline;
        if (!scan && !newer && times.containsKey(name) && changes.isEmpty() && removed.isEmpty()) return;
        touched = true;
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
                errors.add(tr(R.string.ui_delete_failed));
                failed++;
            }
        }
        // 先应用本机删除，避免目录变化时又把刚删除的照片下载回来。
        if (newer || !times.containsKey(name)) {
            reconcile(folder, items, path, source, scan ? copies : index.read(source), newer);
            return;
        }
        // 目录时间未变化时只扩展同名冲突检查，不能触发缺失文件的补传或下载。
        if (scan) plan = BackupChanges.plan(items, copies, this::version, folder);
        transfer(folder, plan, items, path, source, false);
    }

    // 先按远端清单过滤，再分配传输通道，不打开同名文件的本机输入流。
    private Map<Media, Media> conflicts(BackupTarget.Folder folder, BackupChanges plan, String source) {
        Map<Media, Media> replacements = serverFirst ? new LinkedHashMap<>() : Map.of();
        var existing = new ArrayList<Media>();
        plan.uploads().removeIf(item -> {
            var entry = folder.entry(item.name);
            if (entry == null || entry.directory()) return false;
            if (entry.size() < 0) {
                unknown++;
                return true;
            }
            var old = plan.originals().get(item.uri.toString());
            if (entry.size() != item.size || old != null
                    && (old.edited(item, version(item)) || old.remoteEdited(entry))) {
                if (!serverFirst) return false;
                // 先从上传队列移除冲突项。即使服务器原件不可读，也不能反向覆盖。
                Media remote = folder.media(entry);
                if (remote == null || remote.size <= 0) {
                    errors.add(tr(R.string.ui_server_file_unavailable));
                    failed++;
                } else replacements.put(remote, item);
                return true;
            }
            existing.add(item);
            return true;
        });
        index.remember(source, existing, this::version, folder);
        skipped += existing.size();
        return replacements;
    }

    private void upload(BackupTarget.Folder folder, BackupChanges plan, String source, int total)
            throws Exception {
        try {
            batches(folder, plan.uploads(), plan, source, null, null, 0, total, Map.of());
        } finally {
            folder.writer.closeExtras();
        }
    }

    // 仅独立文件并行。改名会修改远端目录清单，必须等前一组的读写全部结束。
    private int width(BackupTarget.Folder folder, List<Media> items, int first, BackupChanges plan) {
        boolean upload = plan != null;
        int count = Math.min(TransferBatch.width(items, first, upload && !folder.writer.smbTarget()),
                transfers.limits.files(upload && folder.sftp()));
        if (folder.yielding()) return 1;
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
            String source, String path, String volume, int offset, int total,
            Map<Media, Media> replacements) throws Exception {
        boolean upload = plan != null;
        Uri granted = upload ? null : access.folder(volume, path);
        String refused = null;
        Set<String> files = null;
        for (int start = 0; start < items.size();) {
            if (interrupted()) throw new InterruptedIOException();
            int first = start;
            int width = width(folder, items, first, plan);
            int count = TransferBatch.queueSize(items, first, width);
            // 改名会占用旧路径，不能跨过它预先调度后面的文件。
            if (upload) {
                for (int i = width; i < count; i++) {
                    var candidate = items.get(first + i);
                    var old = plan.originals().get(candidate.uri.toString());
                    if (old != null && !old.name().equals(candidate.name)) {
                        count = i;
                        break;
                    }
                }
            }
            var failures = new String[count];
            var denied = new boolean[count];
            var moved = new boolean[count];
            transfers.run(items, first, width, count, offset, total, upload ? folder.writer : null, (i, read, bytes) -> {
                int slot = i - first;
                Media item = items.get(i);
                if (!upload) bytes.network(false, false, read::abort);
                String stage = tr(R.string.ui_download_or_write_failed);
                try {
                    if (item.size <= 0) throw new IOException();
                    if (upload) {
                        var old = plan.originals().get(item.uri.toString());
                        moved[slot] = publish(folder, item, old, plan.live(), bytes, read.worker, source);
                    } else {
                        Media local = replacements.get(item);
                        String disk = local == null ? volume : MediaStore.getVolumeName(local.uri);
                        if (local != null) stage = tr(R.string.ui_could_not_replace_local_file);
                        Uri directory = disk.equals(volume) ? granted : access.folder(disk, path);
                        Uri uri = local == null ? folder.download(item, path, disk, bytes, read, directory)
                                : folder.replace(item, local, path, bytes, read, directory);
                        stage = tr(R.string.ui_could_not_register_media_refresh_the);
                        rememberDownload(uri, item, source, path, disk, local == null, folder.entry(item.name));
                    }
                } catch (Exception failure) {
                    if (!upload && denied(failure)) {
                        denied[slot] = true;
                        return;
                    }
                    if (!upload && failure instanceof IllegalArgumentException) stage = tr(R.string.ui_unsupported_folder_or_format);
                    failures[slot] = !upload ? Objects.requireNonNullElse(downloadError(failure), stage)
                            : folder.hasFile(item) ? tr(R.string.ui_replace_failed) : tr(R.string.ui_upload_or_rename_failed);
                }
            });
            for (int slot = 0; slot < count; slot++) {
                Media item = items.get(first + slot);
                if (denied[slot]) {
                    awaiting++;
                    Media local = replacements.get(item);
                    if (refused == null) {
                        refused = local == null ? volume : MediaStore.getVolumeName(local.uri);
                        files = new HashSet<>();
                    }
                    if (local != null && files.size() < 1000 && refused.equals(MediaStore.getVolumeName(local.uri)))
                        files.add(local.uri.toString());
                    continue;
                }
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
                    if (replacements.containsKey(item)) replaced++;
                }
                transfers.transferred += item.size;
            }
            start += count;
        }
        if (refused != null && !stopped()) BackupAccess.waitFor(prefs, path, refused, files);
    }

    // 主动检查以远端实际列表为准。合并按开始时的两份清单取并集，不触发删除或改名。
    private void reconcile(BackupTarget.Folder folder, List<Media> items, String path, String source,
            Map<String, BackupIndex.Copy> copies, boolean merge) throws Exception {
        if (stopped()) throw new InterruptedIOException();
        var plan = BackupChanges.plan(items, copies, this::version, folder, true);
        transfer(folder, plan, items, path, source, merge);
    }

    // 增量备份只下载冲突项，双向同步还会下载本机缺少的文件。
    private void transfer(BackupTarget.Folder folder, BackupChanges plan, List<Media> items,
            String path, String source, boolean merge) throws Exception {
        var replacements = conflicts(folder, plan, source);
        Set<String> excluded = plan.live();
        if (merge) index.collectReleased(source, folder, excluded);
        List<Media> incoming = merge ? folder.remoteOnly(excluded) : new ArrayList<>();
        if (merge) {
            int count = incoming.size();
            incoming.removeIf(item -> item.size < 0);
            unknown += count - incoming.size();
        }
        incoming.addAll(replacements.keySet());
        int total = plan.uploads().size() + incoming.size();
        upload(folder, plan, source, total);
        download(incoming, folder, items, path, source, plan.uploads().size(), replacements);
    }

    private void download(List<Media> incoming, BackupTarget.Folder folder, List<Media> items,
            String path, String source, int offset, Map<Media, Media> replacements) throws Exception {
        if (incoming.isEmpty()) return;
        String volume = prefs.getString("backupVolume:" + path, items.isEmpty()
                ? MediaStore.VOLUME_EXTERNAL_PRIMARY : MediaStore.getVolumeName(items.get(0).uri));
        if (!versions.containsKey(volume)) {
            errors.add(tr(R.string.ui_original_storage_unavailable));
            failed += incoming.size();
            return;
        }
        // 每轮首次需要写入时才查询持久授权。权限不足不进入网络失败重试，也不阻塞其他相册。
        if (mode != Backup.RESTORE && BackupAccess.waiting(prefs, path)) {
            // 只有覆盖原件需要确认时，仍允许添加缺少的新文件。
            if (BackupAccess.filesOnly(prefs, path)) {
                int count = incoming.size();
                incoming.removeIf(replacements::containsKey);
                awaiting += count - incoming.size();
                if (incoming.isEmpty()) return;
            } else {
                awaiting += incoming.size();
                return;
            }
        }
        if (access == null) access = new AlbumAccess(context);
        if (MediaDestination.custom(path) && access.folder(volume, path) == null) {
            BackupAccess.waitFor(prefs, path, volume, Set.of());
            awaiting += incoming.size();
            return;
        }
        batches(folder, incoming, null, source, path, volume, offset, offset + incoming.size(), replacements);
    }

    // 记住系统实际发布的媒体地址和代次，写回引起的媒体事件不应再次上传同一份文件。
    private void rememberDownload(Uri uri, Media remote, String source, String path,
            String volume, boolean inserted, Server.Entry entry) throws IOException {
        long id = ContentUris.parseId(uri);
        Uri file = ContentUris.withAppendedId(MediaStore.Files.getContentUri(volume), id);
        try (var row = context.getContentResolver().query(file,
                new String[]{"_display_name", "generation_modified", "date_modified", "media_type", "relative_path"},
                null, null, null)) {
            if (row == null || !row.moveToFirst()) throw new IOException();
            // 同步期间本机可能新增同名文件，系统自动编号的副本不能继续参与下一轮合并。
            if (!path.equals(row.getString(4))) throw new IOException("保存目录已变化");
            if (!remote.name.equals(row.getString(0))) {
                // 只有媒体库插入时才会生成重名副本，扫描返回的地址不能用来删除文件。
                if (inserted && (MediaDestination.mediaFolder(path, false, false) || MediaDestination.downloads(path)))
                    context.getContentResolver().delete(uri, null, null);
                throw new java.nio.file.FileAlreadyExistsException(remote.name);
            }
            remote.uri = ContentUris.withAppendedId(Media.collection(volume, row.getInt(3)), id);
            remote.modified = row.getLong(1);
            remote.fileModified = row.getLong(2);
            index.save(source, remote, version(remote), entry);
            BackupMedia.published(remote.uri, path, remote.modified);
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
            Set<String> live, TransferBytes bytes, int slot, String source) throws Exception {
        boolean moved = mode == Backup.AUTO && old != null && !old.name().equals(item.name) && !live.contains(old.name())
                && old.volumeVersion().equals(version(item));
        var entry = moved && !old.edited(item, version(item)) ? folder.rename(old, item) : null;
        boolean renamedOnly = entry != null;
        if (!renamedOnly) {
            entry = folder.upload(item, bytes, slot);
            if (moved && !old.name().equalsIgnoreCase(item.name) && !stopped()) folder.delete(old);
        }
        index.save(source, item, version(item), entry);
        return renamedOnly;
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
}
