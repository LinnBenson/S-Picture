package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.job.*;
import android.content.ComponentName;
import android.content.Context;
import android.net.*;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 媒体事件只负责唤醒，断网时由系统等待网络。定时任务补查可能漏掉的本地变化。 */
public final class BackupJob extends JobService {
    private static final int WATCH = 8701, RUN = 8702, POLL = 8703;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final java.util.Set<Gallery> readers = new java.util.HashSet<>();
    private static volatile boolean held;
    private static boolean deferred;
    private static BackupRun active;
    private static Runnable resume;

    static boolean readingRemote() { return held; }

    // 远程浏览期间推迟新的自动任务，在途文件继续传输，避免大视频重复上传。
    static void browsing(Gallery gallery, boolean visible) {
        if (visible) {
            if (!readers.add(gallery)) return;
            if (readers.size() == 1) PreviewService.browsing(true);
            if (resume != null) MAIN.removeCallbacks(resume);
            held = true;
        } else if (readers.remove(gallery) && readers.isEmpty()) {
            PreviewService.browsing(false);
            Context app = gallery.getApplicationContext();
            resume = () -> {
                held = false;
                if (deferred) {
                    deferred = false;
                    enqueue(app);
                }
            };
            MAIN.postDelayed(resume, 1200);
        }
    }
    private static final ExecutorService WORKER = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "AlbumBackup"));
    private static final ExecutorService RENAMES = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "AlbumRename"));
    // 同一时刻只有一个备份和一个静默改名。只在登记操作时持锁，网络请求不占用监视器。
    private static final Object gate = new Object();
    private static final java.util.Set<String> occupied = new java.util.HashSet<>();
    private static final java.util.Set<String> renaming = new java.util.HashSet<>();
    private static boolean syncing, relocating, renamingDirectory;
    private static String currentSource;

    private static void beginSync(boolean restoring) throws InterruptedException {
        synchronized (gate) {
            while (renamingDirectory || restoring && relocating) gate.wait();
            syncing = true;
        }
    }

    static void protect(String source, boolean newAlbum) throws InterruptedException {
        synchronized (gate) {
            while (renaming.contains(source)) gate.wait();
            if (newAlbum) occupied.clear();
            currentSource = source;
            occupied.add(source);
        }
    }

    private static boolean beginRename(String source, Uri uri) {
        synchronized (gate) {
            if (syncing && (uri == null || currentSource == null || occupied.contains(source))) return false;
            if (releasing != null) return false;
            renamingDirectory = uri == null;
            renaming.add(source);
            relocating = true;
            return true;
        }
    }

    static boolean reserveOrigin(String source) {
        synchronized (gate) {
            if (syncing && occupied.contains(source)) return false;
            renaming.add(source);
            return true;
        }
    }

    private static void finishOperation(boolean backup) {
        synchronized (gate) {
            if (backup) {
                syncing = false;
                currentSource = null;
                occupied.clear();
            } else {
                renaming.clear();
                renamingDirectory = relocating = false;
            }
            gate.notifyAll();
        }
    }

    private static final String FOLLOW_UP = "backupFollowUp";
    private static boolean running, again;

    static void resumePending(Context context) {
        var prefs = Backup.prefs(context);
        if (!prefs.getBoolean(FOLLOW_UP, false) || prefs.contains(Backup.MODE)
                || BackupTrash.awaitingConfirmation() || !Backup.enabled(prefs)) return;
        prefs.edit().remove(FOLLOW_UP).apply();
        request(context);
    }
    static volatile String releasing;

    // 排在当前备份之后撤销本机索引，系统确认期间不让下一轮重新登记这些文件。
    static void reserve(String path, Runnable prepare) {
        releasing = path;
        WORKER.execute(() -> {
            synchronized (gate) {
                while (relocating) {
                    try { gate.wait(); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        releasing = null;
                        return;
                    }
                }
            }
            prepare.run();
        });
    }

    // 与释放操作共用单线程队列，关闭相册后不留下迟到的释放记录。
    static void clearReleased(Context context, String source) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            try (var db = new BackupIndex(app)) {
                db.clearReleased(source);
            }
        });
    }

    static void cancelRelease(Context context, String source, java.util.List<BackupIndex.Copy> files) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            try (var db = new BackupIndex(app)) {
                db.cancelRelease(source, files);
            }
        });
    }

    private static volatile int generation;
    private AtomicBoolean stopped;

    static void relocate(Context context, String path, Uri uri) {
        Context app = context.getApplicationContext();
        var prefs = Backup.prefs(app);
        if (!Backup.albums(prefs).contains(path)) return;
        String source = Backup.source(prefs, path);
        int token = generation;
        RENAMES.execute(() -> {
            var run = new BackupRun(() -> token != generation || !source.equals(Backup.source(prefs, path)));
            try {
                if (beginRename(source, uri)) {
                    try {
                        if (BackupRelocation.attempt(app, path, uri, run)) return;
                    } finally {
                        finishOperation(false);
                    }
                }
            } catch (Exception unavailable) {
                // 失败不打断本地操作，由下一轮备份按原索引重试。
            }
            MAIN.post(() -> {
                if (run.getAsBoolean() || !Backup.albums(prefs).contains(path)) return;
                if (prefs.getInt(Backup.STATUS + path, Backup.WAIT) != Backup.BUSY)
                    prefs.edit().remove(Backup.STATUS + path).apply();
                request(app);
            });
        });
    }

    // 被强行停止后系统可能丢弃监听，仅在缺失时补登。
    static void ensure(Context context) {
        var prefs = Backup.prefs(context);
        if (VaultBackup.enabled(prefs) && !VaultBackup.allowed(context)) {
            VaultBackup.disable(context);
            return;
        }
        if (!Backup.enabled(prefs)) {
            // 没有活动相册时不额外唤醒手机，只在进入应用后按日回收过期记录。
            long last = prefs.getLong("backupMaintenance", 0);
            if (System.currentTimeMillis() - last >= TimeUnit.DAYS.toMillis(1)) {
                WORKER.execute(() -> {
                    String session = prefs.getString(Backup.SESSION, "");
                    if (session.isEmpty()) return;
                    try (var db = new BackupIndex(context, session)) {
                        db.maintain(prefs, session, android.provider.MediaStore.getExternalVolumeNames(context));
                    } catch (android.database.sqlite.SQLiteException unavailable) {
                        // 存储空间不足时，留到下次维护。
                    }
                });
            }
            return;
        }
        resumePending(context);
        var scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(POLL) == null || !Backup.albums(prefs).isEmpty()
                && scheduler.getPendingJob(WATCH) == null) configure(context);
    }

    private static void waiting(Context context) {
        var prefs = Backup.prefs(context);
        var edit = prefs.edit();
        if (prefs.getInt(VaultBackup.STATUS, Backup.WAIT) == Backup.BUSY) edit.remove(VaultBackup.STATUS);
        for (String path : Backup.albums(prefs)) {
            if (prefs.getInt(Backup.STATUS + path, Backup.WAIT) == Backup.BUSY)
                edit.remove(Backup.STATUS + path);
        }
        edit.apply();
    }

    static void configure(Context context) {
        BackupTrash.reset();
        generation++;
        BackupRetry.checkTarget(Backup.prefs(context));
        if (active != null) active.cancel();
        var scheduler = context.getSystemService(JobScheduler.class);
        if (!Backup.enabled(Backup.prefs(context))) {
            scheduler.cancel(WATCH);
            scheduler.cancel(POLL);
            deferred = false;
            again = false;
            scheduler.cancel(RUN);
            return;
        }
        // 保留已经登记的监听，避免设置变化时丢掉正在聚合的媒体事件。
        if (Backup.albums(Backup.prefs(context)).isEmpty()) scheduler.cancel(WATCH);
        else ensureWatch(context);
        if (scheduler.getPendingJob(POLL) == null)
            schedule(context, new JobInfo.Builder(POLL, new ComponentName(context, BackupJob.class))
                    .setPeriodic(TimeUnit.HOURS.toMillis(1)).build());
        request(context);
    }

    static void ensureWatch(Context context) {
        if (context.getSystemService(JobScheduler.class).getPendingJob(WATCH) == null) watch(context);
    }

    private static void watch(Context context) {
        var trigger = new JobInfo.TriggerContentUri(Uri.parse("content://media/"),
                JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS);
        schedule(context, new JobInfo.Builder(WATCH, new ComponentName(context, BackupJob.class))
                .addTriggerContentUri(trigger).setTriggerContentUpdateDelay(3000)
                .setTriggerContentMaxDelay(15000).build());
    }

    static void request(Context context) {
        enqueue(context);
    }

    private static void enqueue(Context context) {
        var prefs = Backup.prefs(context);
        if (!Backup.enabled(prefs)) return;
        // 其他相册照常备份，等待系统确认的相册在授权结束后补跑。
        if (BackupTrash.awaitingConfirmation()) prefs.edit().putBoolean(FOLLOW_UP, true).apply();
        if (held && prefs.getInt(Backup.MODE, Backup.AUTO) == Backup.AUTO) {
            deferred = true;
            return;
        }
        if (running) {
            again = true;
            return;
        }
        var job = new JobInfo.Builder(RUN, new ComponentName(context, BackupJob.class));
        if (prefs.getBoolean(Backup.MOBILE, false)) job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        else job.setRequiredNetwork(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build());
        // 媒体变更和后台重试共用原截止时间，不因连续拍照提早连接或延长等待。
        int mode = prefs.getInt(Backup.MODE, Backup.AUTO);
        long delay = mode == Backup.RESTORE ? 0 : BackupRetry.remaining(prefs);
        if (delay > 0) job.setMinimumLatency(delay);
        else if (Build.VERSION.SDK_INT >= 31 && mode != Backup.AUTO) {
            try {
                if (context.getSystemService(JobScheduler.class).schedule(job.setExpedited(true).build())
                        == JobScheduler.RESULT_SUCCESS) return;
            } catch (RuntimeException unavailable) {
                // 部分系统会直接拒绝加急任务。
            }
            job.setExpedited(false);
        }
        schedule(context, job.build());
    }

    private static void schedule(Context context, JobInfo job) {
        try {
            if (context.getSystemService(JobScheduler.class).schedule(job) == JobScheduler.RESULT_SUCCESS) return;
        } catch (RuntimeException unavailable) {
            // 调度配额不足不影响原来的相册操作。
        }
        Backup.message(Backup.prefs(context), tr(R.string.ui_cannot_schedule_backup_right_now), true);
    }

    @Override public boolean onStartJob(JobParameters params) {
        var prefs = Backup.prefs(this);
        if (!Backup.enabled(prefs)) return false;
        if (params.getJobId() == POLL) {
            if (!running && BackupSync.due(prefs)
                    && !deferred && getSystemService(JobScheduler.class).getPendingJob(RUN) == null) {
                enqueue(this);
            }
            return false;
        }
        if (params.getJobId() == WATCH) {
            // 内容触发器只执行一次，先重新登记，传输期间的新变化合并到下一轮。
            watch(this);
            // 已排队的任务启动后会读取最新清单，不替换它，也不重置断网或失败退避时间。
            if (!running && getSystemService(JobScheduler.class).getPendingJob(RUN) != null) return false;
            request(this);
            return false;
        }
        if (held && prefs.getInt(Backup.MODE, Backup.AUTO) == Backup.AUTO) {
            deferred = true;
            return false;
        }
        boolean manual = prefs.getInt(Backup.MODE, Backup.AUTO) != Backup.AUTO && BackupRetry.explicit(prefs);
        running = true;
        again = false;
        int token = generation;
        AtomicBoolean cancel = stopped = new AtomicBoolean();
        BackupRun run = active = new BackupRun(() -> cancel.get() || token != generation);
        WORKER.execute(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            boolean retry = false;
            BackupSync sync = null;
            try {
                sync = new BackupSync(getApplicationContext(), run);
                beginSync(prefs.getInt(Backup.MODE, Backup.AUTO) == Backup.RESTORE);
                try {
                    retry = sync.run();
                } finally {
                    finishOperation(true);
                }
            } catch (Exception failure) {
                if (!cancel.get() && token == generation) {
                    Backup.message(prefs, tr(R.string.ui_backup_interrupted_try_again_later), true);
                    retry = true;
                }
            }
            BackupTrash trash = sync == null ? null : sync.trash;
            boolean reschedule = retry;
            var problem = sync == null ? null : sync.connectionProblem();
            boolean connected = sync != null && sync.connected();
            MAIN.post(() -> {
                if (cancel.get()) return;
                active = null;
                running = false;
                Backup.progress = null;
                waiting(this);
                // 取消、切换目标或浏览打断后，旧任务不能修改新目标的提醒或重试时间。
                boolean valid = token == generation && Backup.enabled(prefs);
                if (valid && problem != null) BackupRetry.failed(prefs, problem, manual);
                else if (valid && connected) BackupRetry.clear(prefs);
                if (valid && trash != null && trash.needed() && !prefs.contains(Backup.MODE)) {
                    // 授权可能跨越多个媒体通知，保留补跑请求直到同步范围解除。
                    if (again || reschedule) prefs.edit().putBoolean(FOLLOW_UP, true).apply();
                    trash.request();
                    jobFinished(params, false);
                    if (again) request(this);
                    return;
                }
                boolean delayed = valid && reschedule && problem != null;
                jobFinished(params, reschedule && !again && !delayed && valid);
                if (!Backup.enabled(prefs)) configure(this);
                else if (again || delayed) request(this);
                else if (valid) resumePending(this);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (params.getJobId() != RUN) return false;
        if (stopped != null) stopped.set(true);
        if (active != null) active.cancel();
        active = null;
        waiting(this);
        running = false;
        Backup.progress = null;
        return Backup.enabled(Backup.prefs(this));
    }
}
