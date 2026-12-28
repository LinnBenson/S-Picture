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
    private BackupTarget target;
    private BackupIndex index;
    private final BackupTransfers transfers;
    private volatile long nextCheck;
    private volatile boolean blocked;
    private final int mode;
    private final String syncPath;
    private final boolean serverFirst;
    private AlbumAccess access;
    private int awaiting;
    private int saved, replacedLocal, replacedRemote, skipped, unknown, renamed, deleted, downloaded, failed;
    private final Map<String, BackupIndex.Origin> moving = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, String> originsBySource = new HashMap<>();
    private final Map<String, BackupTarget.Folder> origins = new HashMap<>();
    private final Set<String> errors = new LinkedHashSet<>();

    BackupSync(Context context, BackupRun cancelled) {
        this.context = context;
        this.cancelled = cancelled;
        prefs = Backup.prefs(context);
        var limits = new NetworkConcurrency.Transfer(prefs);
        transfers = new BackupTransfers(limits, cancelled, this::interrupted);
        serverFirst = prefs.getBoolean(Backup.SERVER_FIRST, false);
        mode = prefs.getInt(Backup.MODE, Backup.AUTO);
        syncPath = mode == Backup.MERGE ? prefs.getString(Backup.SYNC_PATH, null) : null;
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
        return BackupRelocation.permitted(context, prefs);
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
    BackupTrash trash;
    private boolean scan, missingLogin;

    static boolean due(SharedPreferences prefs) {
        long elapsed = System.currentTimeMillis() - prefs.getLong(LAST_SCAN, 0);
        return elapsed < 0 || elapsed >= 45 * 60_000L;
    }

    boolean run() throws Exception {
        if (!Backup.enabled(prefs) || cancelled.getAsBoolean()) return false;
        if (!permitted()) return true;
        var albums = Backup.albums(prefs);
        if (syncPath != null) {
            if (!albums.contains(syncPath)) {
                prefs.edit().remove(Backup.MODE).remove(Backup.SYNC_PATH).apply();
                return false;
            }
            albums = Set.of(syncPath);
        }
        String session = prefs.getString(Backup.SESSION, "");
        String key = prefs.getString(Backup.TARGET, "");
        boolean mediaAccess = hasAccess();
        boolean vault = syncPath == null && VaultBackup.enabled(prefs);
        if (vault && !VaultBackup.allowed(context)) {
            VaultBackup.clear(prefs.edit()).apply();
            Backup.message(prefs, tr(R.string.ui_set_a_screen_lock_and_album), true);
            vault = false;
            if (!Backup.enabled(prefs)) return false;
        }
        boolean noLogin = !prefs.contains(key) || !prefs.contains(AlbumPasswords.slot(key));
        if (noLogin && mode != Backup.RESTORE) {
            // 登录信息缺失时不反复唤醒或尝试登录，等待用户保存凭据。
            prefs.edit().remove(Backup.MODE).remove(Backup.SYNC_PATH).apply();
            missingLogin = Backup.enabled(prefs);
            if (!missingLogin) Backup.message(prefs, tr(R.string.ui_check_the_destination_and_save_your), true);
            return false;
        }
        if (noLogin || !mediaAccess && (!vault || mode == Backup.RESTORE)) {
            var edit = prefs.edit().remove(Backup.MODE).remove(Backup.SYNC_PATH).remove(BackupRestore.PATH);
            if (vault && mode != Backup.RESTORE) edit.putInt(VaultBackup.STATUS, Backup.ERROR);
            if (mode == Backup.RESTORE) albums = Set.of(prefs.getString(BackupRestore.PATH, ""));
            for (String path : albums) edit.putInt(Backup.STATUS + path, Backup.ERROR);
            edit.apply();
            Backup.message(prefs, !mediaAccess ? tr(R.string.ui_allow_access_to_photos_and_videos) : tr(R.string.ui_check_the_destination_and_save_your), true);
            return false;
        }
        scan = syncPath == null && (mode != Backup.AUTO || due(prefs));
        boolean discover = syncPath == null && mediaAccess && mode == Backup.MERGE;
        // 仅备份加密相册时不访问公共媒体库，也不打开普通备份索引。
        boolean ordinary = mediaAccess && (discover || !albums.isEmpty() || mode == Backup.RESTORE);
        if (syncPath != null) prefs.edit().putInt(Backup.STATUS + syncPath, Backup.BUSY).apply();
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
            Map<String, BackupAlbums.Candidate> candidates = Map.of();
            try {
                if (discover) candidates = BackupAlbums.discover(context, target, cancelled);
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

            if (mode == Backup.MERGE) trash = new BackupTrash(prefs, syncPath);
            if (db != null && scan) db.maintain(prefs, session, versions.keySet());
            // 单相册同步不推进其他相册共用的媒体库代次或定时检查时间。
            BackupMedia local = syncPath != null || albums.isEmpty() || !fullAccess() ? null
                    : new BackupMedia(context, albums, versions, cancelled);
            // 单相册只读其他相册的本机映射。确认媒体地址跨目录移动后才访问来源文件。
            var linked = Backup.albums(prefs);
            var conflicts = BackupAlbums.conflicts(prefs);
            var confirming = BackupTrash.pendingPaths();
            if (linked.size() > 1) {
                for (String path : linked) {
                    if (conflicts.contains(path) || path.equals(BackupJob.releasing) || confirming.contains(path) || prefs.contains(Backup.RESUME + path)) continue;
                    String source = Backup.source(prefs, path);
                    String folder = prefs.getString("backupFolder:" + source, null);
                    if (folder != null) originsBySource.put(source, folder);
                }
            }
            if (!candidates.isEmpty()) {
                albums = new LinkedHashSet<>(albums);
                albums.addAll(candidates.keySet());
            }
            var pending = candidates.entrySet().iterator();
            var listedFolders = new HashMap<String, BackupTarget.Folder>();
            var inspected = new HashSet<String>();
            boolean reserved = false;
            for (String path : albums) {
                if (conflicts.contains(path)) {
                    prefs.edit().putInt(Backup.STATUS + path, Backup.ERROR).apply();
                    errors.add(tr(R.string.ui_album_name_already_exists));
                    unknown++;
                    continue;
                }
                if (path.equals(BackupJob.releasing) || confirming.contains(path)) {
                    reserved = true;
                    continue;
                }
                if (stopped()) return false;
                int before = failed + unknown;
                int pendingBefore = awaiting;
                Backup.progress = null;
                try {
                    origins.clear();
                    moving.clear();
                    var candidate = candidates.get(path);
                    BackupTarget.Folder listed = null;
                    if (candidate != null) {
                        if (!inspected.contains(path)) discoverBatch(pending, inspected, listedFolders);
                        before = failed + unknown;
                        listed = listedFolders.remove(path);
                        if (listed == null) continue;
                    }
                    String source = Backup.source(prefs, path);
                    String name = candidate == null ? BackupAlbums.name(prefs, path) : candidate.name();
                    if (mode == Backup.AUTO && local != null && !local.changed(path)
                            && name.equals(prefs.getString("backupFolder:" + source, name))
                            && (!scan || target.containsFolder(name))) continue;
                    BackupJob.protect(source, true);
                    if (stopped()) return false;
                    sync(path, source, name, listed);
                } catch (Exception unavailable) {
                    if (target.connectionFailure() != null) return !stopped();
                    errors.add(tr(R.string.ui_folder_or_connection_error));
                    failed++;
                }
                if (stopped()) return false;
                boolean needsAccess = pendingBefore != awaiting
                        || BackupAccess.waiting(prefs, path) && !BackupAccess.uploadOnly(prefs, path);
                int status = failed + unknown != before ? Backup.ERROR : needsAccess ? Backup.ACCESS : Backup.DONE;
                prefs.edit().putInt(Backup.STATUS + path, status).apply();
            }
            if (scan && failed == 0 && !stopped())
                prefs.edit().putLong(LAST_SCAN, System.currentTimeMillis()).apply();
            if (local != null && !reserved && awaiting == 0 && failed == 0 && unknown == 0 && !stopped()) local.finish();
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
            if (replacedLocal > 0) summary.add(tr(R.string.ui_replaced_on_device) + replacedLocal + tr(R.string.ui_item_unit));
            if (replacedRemote > 0) summary.add(tr(R.string.ui_replaced_on_server) + replacedRemote + tr(R.string.ui_item_unit));
            if (unknown > 0) summary.add(tr(R.string.ui_skipped_unknown_sizes) + unknown + tr(R.string.ui_item_unit));
            if (skipped > 0) summary.add(tr(R.string.ui_skipped_matching_names) + skipped + tr(R.string.ui_item_unit));
            if (renamed > 0) summary.add(tr(R.string.ui_renamed) + renamed + tr(R.string.ui_item_unit));
            if (deleted > 0) summary.add(tr(R.string.ui_deleted) + deleted + tr(R.string.ui_item_unit));
            if (failed > 0) summary.add(String.join("、", errors) + tr(R.string.ui_will_retry));
            Backup.message(prefs, summary.toString(), failed + unknown > 0);
        }
        if (mode != Backup.AUTO && (failed == 0 || trash != null && trash.needed()) && !cancelled.getAsBoolean())
            prefs.edit().remove(Backup.MODE).remove(Backup.SYNC_PATH).apply();
        return failed > 0;
    }

    // 复用目录清单，按条目总数限制预读量。大相册单独处理，避免同时保留多份大清单。
    private void discoverBatch(Iterator<Map.Entry<String, BackupAlbums.Candidate>> pending,
            Set<String> inspected, Map<String, BackupTarget.Folder> listed) throws Exception {
        var group = new LinkedHashMap<String, BackupAlbums.Candidate>();
        int entries = 0;
        while (pending.hasNext() && entries < 4096) {
            if (interrupted()) throw new InterruptedIOException();
            var pair = pending.next();
            inspected.add(pair.getKey());
            try {
                var folder = target.open(pair.getValue().name(), false);
                if (!folder.hasMedia()) continue;
                entries += folder.entryCount();
                listed.put(pair.getKey(), folder);
                group.put(pair.getKey(), pair.getValue());
            } catch (Exception failure) {
                if (stopped() || target.connectionFailure() != null) throw failure;
                errors.add(tr(R.string.ui_folder_or_connection_error));
                failed++;
            }
        }
        try {
            var added = BackupAlbums.register(context, group, cancelled);
            listed.keySet().retainAll(added);
            for (String path : added) trash.include(path);
        } catch (Exception failure) {
            listed.clear();
            throw failure;
        }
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

    // 恢复只读目标相册，不做上传、改名或删除。
    private boolean restoreReleased() {
        String path = prefs.getString(BackupRestore.PATH, null);
        if (stopped()) return false;
        if (path == null || !Backup.albums(prefs).contains(path) || BackupAlbums.conflicts(prefs).contains(path)) {
            prefs.edit().remove(Backup.MODE).remove(Backup.SYNC_PATH).remove(BackupRestore.PATH).apply();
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
        prefs.edit().remove(Backup.MODE).remove(Backup.SYNC_PATH).remove(BackupRestore.PATH)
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

    private void sync(String path, String source, String name, BackupTarget.Folder listed) throws Exception {
        var items = Media.read(context.getContentResolver(), "external", null, path, cancelled);
        String resume = prefs.getString(Backup.RESUME + path, null);
        var copies = index.read(source);
        if (resume != null) {
            var baseline = BackupChanges.plan(items, new HashMap<>(copies), this::version, false);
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
        boolean merge = mode == Backup.MERGE;
        String slot = "backupFolder:" + source;
        String previous = prefs.getString(slot, null);
        if (stopped() || !permitted()) throw new InterruptedIOException();
        boolean renamedAlbum = previous != null && !previous.equals(name);
        if (renamedAlbum) {
            target.rename(previous, name);
            prefs.edit().putString(slot, name).apply();
            originsBySource.put(source, name);
            renamed++;
        }

        var protectedUris = index.unconfirmed(source, items, copies, this::version);
        var plan = BackupChanges.plan(items, new HashMap<>(copies), this::version, merge);
        if (merge) for (var old : plan.missing())
            if (protectedUris.contains(old.uri())) plan.live().add(old.name());
        if (mode == Backup.AUTO && !scan && !renamedAlbum && plan.uploads().isEmpty()) return;
        prefs.edit().putInt(Backup.STATUS + path, Backup.BUSY).apply();
        boolean absent = !target.containsFolder(name);
        if (!absent && !merge && plan.uploads().isEmpty()) return;
        if (absent && merge && serverFirst && previous != null) {
            // 先让系统确认，再重建目录。未上传过的新文件不会进入回收站。
            boolean pending = false;
            for (var item : items) {
                var old = copies.get(item.uri.toString());
                if (!item.trash && old != null && old.name().equals(item.name) && old.volumeVersion().equals(version(item))) {
                    trash.add(item);
                    pending = true;
                    awaiting++;
                }
            }
            if (pending) return;
        }
        if (absent) {
            // 目录整体缺失时重新上传全部现存文件，不能沿用逐文件缺失的删除规则。
            if (merge) {
                var obsolete = new ArrayList<BackupIndex.Copy>();
                for (var old : plan.missing()) {
                    if (interrupted()) throw new InterruptedIOException();
                    if (!protectedUris.contains(old.uri()) && gone(old, path)) obsolete.add(old);
                }
                index.forget(source, obsolete);
            }
            plan = BackupChanges.plan(items, new HashMap<>(), this::version, true);
            if (plan.uploads().isEmpty() && ((merge && serverFirst) || previous == null)) return;
            // 建目录前撤销已失效的成功记录。中途断网时，下一轮只需补传未完成项。
            if (!copies.isEmpty()) {
                var invalid = new ArrayList<BackupIndex.Copy>();
                for (var item : plan.uploads()) {
                    var old = copies.get(item.uri.toString());
                    if (old != null) invalid.add(old);
                }
                if (stopped()) throw new InterruptedIOException();
                index.forget(source, invalid);
            }
        }
        var folder = listed == null ? target.open(name, true, merge) : listed;
        prefs.edit().putString(slot, name).apply();
        // 释放标记必须先于删除判断生效，不能等到挑选下载项时才过滤。
        if (merge) {
            plan.live().addAll(index.releasedNames(source));
            if (!absent) reconcileMissing(folder, path, source, plan);
        }
        transfer(folder, plan, items, path, source, merge);
    }

    // 只有手动同步读到完整清单后才向远端传播本机删除。
    private void reconcileMissing(BackupTarget.Folder folder, String path, String source,
            BackupChanges plan) throws Exception {
        var obsolete = new ArrayList<BackupIndex.Copy>();
        try {
            for (var old : plan.missing()) {
                if (interrupted()) throw new InterruptedIOException();
                if (plan.live().contains(old.name())) {
                    // 同名新地址成功登记时由唯一索引替换，写入失败仍保留原基准。
                    continue;
                }
                if (!gone(old, path)) {
                    plan.live().add(old.name());
                    continue;
                }
                var entry = folder.entry(old.name());
                if (entry != null && (entry.directory() || entry.size() < 0)) throw new IOException();
                var action = BackupDecision.compare(old.size(), null, entry == null ? null : entry.size(), true, serverFirst);
                if (action == BackupDecision.DELETE_REMOTE) {
                    if (stopped() || !permitted()) throw new InterruptedIOException();
                    folder.deleteCurrent(old.name());
                    deleted++;
                }
                if (action != BackupDecision.DOWNLOAD) obsolete.add(old);
                if (obsolete.size() == 300) {
                    index.forget(source, obsolete);
                    obsolete.clear();
                }
            }
        } finally {
            // 断网或取消时也落盘已经完成的删除，避免下次误处理同名新文件。
            index.forget(source, obsolete);
        }
    }

    private BackupChanges conflicts(BackupTarget.Folder folder, BackupChanges plan, String source,
            boolean merge, List<Media> candidates, Map<String, Long> previousNames,
            Map<Media, Media> replacements) throws Exception {
        var existing = new ArrayList<Media>();
        var uploads = new ArrayList<Media>();
        Set<String> known = originsBySource.isEmpty() || originsBySource.size() == 1 && originsBySource.containsKey(source)
                ? Set.of() : index.knownUris(candidates, plan.originals());
        for (var item : candidates) {
            if (interrupted()) throw new InterruptedIOException();
            var old = plan.originals().get(item.uri.toString());
            boolean rename = old != null && !old.name().equals(item.name);
            if (rename) {
                folder.lookup(old.name());
                plan.live().add(old.name());
                var prior = folder.entry(old.name());
                if (prior != null && (prior.directory() || prior.size() < 0)) throw new IOException();
                // 服务器改过内容时保留其版本，沿用本机新名称，再按普通冲突下载。
                if (serverFirst && prior != null && prior.size() != old.size() && !folder.exists(item.name)) {
                    if (stopped() || !permitted()) throw new InterruptedIOException();
                    folder.renameCurrent(old.name(), item.name);
                }
            }
            boolean existed = folder.exists(item.name);
            if (old == null && known.contains(item.uri.toString()) && tryMove(folder, source, item)) {
                continue;
            }
            var entry = folder.entry(item.name);
            if (entry != null && (entry.directory() || entry.size() < 0)) {
                unknown++;
                continue;
            }
            Long previous = old == null || rename || !old.volumeVersion().equals(version(item)) ? null : old.size();
            if (old == null && existed) previous = previousNames.get(item.name);
            var action = BackupDecision.compare(previous, item.size, entry == null ? null : entry.size(), merge, serverFirst);
            if (action == BackupDecision.UPLOAD) {
                uploads.add(item);
                continue;
            }
            if (action == BackupDecision.TRASH) {
                trash.add(item);
                awaiting++;
            } else if (action == BackupDecision.DOWNLOAD) {
                Media remote = folder.media(entry);
                if (remote == null || remote.size <= 0) {
                    errors.add(tr(R.string.ui_server_file_unavailable));
                    failed++;
                } else replacements.put(remote, item);
            } else if (entry != null && entry.size() == item.size) {
                if (rename && !old.name().equalsIgnoreCase(item.name) && folder.exists(old.name()))
                    folder.finishRename(old, serverFirst);
                if (old == null || rename || old.generation() != item.modified
                        || !old.volumeVersion().equals(version(item)) || old.size() != item.size)
                    existing.add(item);
                skipped++;
            }
        }
        index.remember(source, existing, this::version);
        return new BackupChanges(uploads, plan.originals(), List.of(), plan.live());
    }

    // 媒体地址跨目录不变时优先走服务器移动。失败后仍从本机上传，成功前不删旧副本。
    private boolean tryMove(BackupTarget.Folder destination, String source, Media item) throws Exception {
        if (originsBySource.isEmpty()
                || originsBySource.size() == 1 && originsBySource.containsKey(source)) return false;
        var origin = index.origin(item.uri.toString(), version(item));
        if (origin == null || source.equals(origin.source()) || !origin.copy().volumeVersion().equals(version(item)))
            return false;
        BackupJob.protect(origin.source(), false);
        if (!origin.equals(index.origin(item.uri.toString(), version(item)))) return false;
        String name = originsBySource.get(origin.source());
        if (name == null || !target.containsFolder(name)
                || name.equals(prefs.getString("backupFolder:" + source, null))) return false;
        var from = origins.get(name);
        if (from == null) {
            from = target.open(name, false, false);
            origins.put(name, from);
        }
        var destinationEntry = destination.entry(item.name);
        if (destinationEntry != null && (destinationEntry.directory() || destinationEntry.size() < 0))
            throw new IOException();
        var old = origin.copy();
        from.lookup(old.name());
        var entry = from.entry(old.name());
        if (entry != null && (entry.directory() || entry.size() < 0)) throw new IOException();
        if (entry != null && entry.size() != old.size()) {
            // 原位置已有其他版本。仅本机优先时在新位置写入成功后清理它。
            if (serverFirst) {
                // 目标已有独立副本时按目标内容决策，保留来源文件。目标为空则移动服务器的新版本。
                if (destinationEntry == null) {
                    var current = new BackupIndex.Copy(old.uri(), old.name(), entry.size(),
                            old.generation(), old.volumeVersion());
                    if (from.moveTo(current, destination, item.name) == null) throw new IOException();
                    renamed++;
                }
                return false;
            }
            if (destination.exists(item.name) && destination.entry(item.name).size() == item.size) {
                from.deleteCurrent(old.name());
                index.relocate(origin, source, item, version(item));
                renamed++;
                return true;
            }
            moving.put(old.uri(), origin);
            return false;
        }
        if (entry != null && old.size() == item.size && !destination.exists(item.name)) {
            try {
                var moved = from.moveTo(old, destination, item.name);
                if (moved != null) {
                    index.relocate(origin, source, item, version(item));
                    renamed++;
                    return true;
                }
            } catch (Exception unavailable) {
                if (interrupted()) throw new InterruptedIOException();
                if (AddressRoutes.unreachable(unavailable)) throw unavailable;
                destination.lookup(item.name);
            }
        }
        if (!destination.exists(item.name) || !serverFirst && destination.entry(item.name).size() != item.size)
            moving.put(old.uri(), origin);
        else if (destination.entry(item.name).size() == item.size) {
            from.delete(old);
            index.relocate(origin, source, item, version(item));
            renamed++;
            return true;
        }
        return false;
    }

    // 仅独立文件并行。改名会修改远端目录清单，必须等前一组的读写全部结束。
    private int width(BackupTarget.Folder folder, List<Media> items, int first, BackupChanges plan) {
        boolean upload = plan != null;
        int count = Math.min(TransferBatch.width(items, first, upload && !folder.writer.smbTarget()),
                transfers.limits.files(folder.server(), upload, items.get(first).size));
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
            transfers.run(folder.server(), items, first, width, count, offset, total, upload ? folder.writer : null, (i, read, bytes) -> {
                int slot = i - first;
                Media item = items.get(i);
                if (!upload) bytes.network(false, false, read::abort);
                String stage = tr(R.string.ui_download_or_write_failed);
                try {
                    if (item.size <= 0) throw new IOException();
                    if (upload) {
                        var old = plan.originals().get(item.uri.toString());
                        if (old != null && !old.name().equals(item.name)) read.unsampled = true;
                        moved[slot] = publish(folder, item, old, bytes, read.worker, source);
                    } else {
                        Media local = replacements.get(item);
                        String disk = local == null ? volume : MediaStore.getVolumeName(local.uri);
                        if (local != null) stage = tr(R.string.ui_could_not_replace_local_file);
                        Uri directory = disk.equals(volume) ? granted : access.folder(disk, path);
                        Uri uri = local == null ? folder.download(item, path, disk, bytes, read, directory)
                                : folder.replace(item, local, path, bytes, read, directory);
                        stage = tr(R.string.ui_could_not_register_media_refresh_the);
                        rememberDownload(uri, item, source, path, disk, local == null);
                    }
                } catch (Exception failure) {
                    read.unsampled = true;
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
                    if (folder.hasFile(item)) replacedRemote++;
                } else {
                    downloaded++;
                    if (replacements.containsKey(item)) replacedLocal++;
                }
                transfers.transferred += item.size;
            }
            start += count;
        }
        if (refused != null && !stopped()) BackupAccess.waitFor(prefs, path, refused, files);
    }

    // 增量备份只下载冲突项，双向同步还会下载本机缺少的文件。
    private void transfer(BackupTarget.Folder folder, BackupChanges plan, List<Media> items,
            String path, String source, boolean merge) throws Exception {
        var previousNames = new HashMap<String, Long>();
        for (var copy : plan.missing()) {
            if (plan.live().contains(copy.name())) previousNames.put(copy.name(), copy.size());
        }
        var replacements = new LinkedHashMap<Media, Media>();
        var incoming = new ArrayList<Media>();
        int uploaded = 0;
        try {
            // 手动同步已有完整清单。增量备份按小批查询并立即上传，首批不用等全部属性返回。
            int size = plan.uploads().size();
            int limit = merge ? Math.max(1, size) : TransferBatch.MAX_FILES * 8;
            for (int start = 0; start < size; start += limit) {
                var candidates = plan.uploads().subList(start, Math.min(size, start + limit));
                if (!merge) folder.lookupBatch(candidates, transfers.limits, this::interrupted);
                var batch = conflicts(folder, plan, source, merge, candidates, previousNames, replacements);
                if (merge) collectIncoming(folder, plan.live(), incoming);
                int total = merge ? batch.uploads().size() + incoming.size() + replacements.size() : size;
                batches(folder, batch.uploads(), batch, source, null, null, merge ? 0 : start, total, Map.of());
                uploaded += batch.uploads().size();
            }
            if (merge && size == 0) collectIncoming(folder, plan.live(), incoming);
        } finally {
            folder.writer.closeExtras();
        }
        incoming.addAll(replacements.keySet());
        download(incoming, folder, items, path, source, uploaded, replacements);
    }

    private void collectIncoming(BackupTarget.Folder folder, Set<String> excluded, List<Media> incoming) {
        for (var item : folder.remoteOnly(excluded)) {
            if (item.size < 0) unknown++;
            else incoming.add(item);
        }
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
            String volume, boolean inserted) throws IOException {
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
            index.save(source, remote, version(remote));
            BackupMedia.published(remote.uri, path, remote.modified);
        }
    }

    private String version(Media item) {
        return versions.getOrDefault(MediaStore.getVolumeName(item.uri), "");
    }

    // 相册缺项也可能是移动、挂载变化或权限收回。只处理已入回收站或确实消失的原记录。
    private boolean gone(BackupIndex.Copy old, String path) {
        Uri uri = Uri.parse(old.uri());
        String volume = MediaStore.getVolumeName(uri);
        if (old.volumeVersion().isEmpty() || !old.volumeVersion().equals(versions.get(volume))) return false;
        Bundle args = new Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        try (var row = context.getContentResolver().query(uri,
                new String[]{"is_trashed", "is_pending", "relative_path"}, args, null)) {
            if (row == null) return false;
            if (row.moveToFirst()) {
                String current = row.getString(2);
                return row.getInt(1) == 0 && (row.getInt(0) != 0 || current != null
                        && !current.equals(path) && !Backup.albums(prefs).contains(current));
            }
            // 部分授权时，缺少的记录可能只是用户取消了访问权限。
            return fullAccess() && MediaStore.getExternalVolumeNames(context).contains(volume)
                    && old.volumeVersion().equals(MediaStore.getVersion(context, volume));
        }
    }

    private boolean publish(BackupTarget.Folder folder, Media item, BackupIndex.Copy old,
            TransferBytes bytes, int slot, String source) throws Exception {
        boolean moved = old != null && !old.name().equals(item.name)
                && old.volumeVersion().equals(version(item));
        var prior = moved ? folder.entry(old.name()) : null;
        var entry = prior != null && prior.size() == old.size() && old.size() == item.size
                ? folder.rename(old, item) : null;
        boolean renamedOnly = entry != null;
        if (!renamedOnly) {
            folder.upload(item, bytes, slot);
            if (moved && !old.name().equalsIgnoreCase(item.name) && !stopped())
                folder.finishRename(old, serverFirst);
        }
        var origin = moving.remove(item.uri.toString());
        if (origin != null) {
            String name = originsBySource.get(origin.source());
            var from = origins.get(name);
            if (from == null || stopped()) throw new InterruptedIOException();
            synchronized (from) {
                from.finishRename(origin.copy(), serverFirst);
            }
            index.relocate(origin, source, item, version(item));
        } else index.save(source, item, version(item));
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
