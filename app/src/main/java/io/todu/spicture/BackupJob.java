package io.todu.spicture;

import android.app.job.*;
import android.content.ComponentName;
import android.content.Context;
import android.net.*;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 媒体事件只负责唤醒，断网时由系统等待网络。没有关联相册时不保留任务。 */
public final class BackupJob extends JobService {
    private static final int WATCH = 8701, RUN = 8702;
    private static final ExecutorService WORKER = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "AlbumBackup"));
    private static boolean running, again;
    static volatile String releasing;

    // 排在当前备份之后撤销本机索引，系统确认期间不让下一轮重新登记这些文件。
    static void reserve(String path, Runnable prepare) {
        releasing = path;
        WORKER.execute(prepare);
    }

    private static volatile int generation;
    private AtomicBoolean stopped;

    // 被强行停止后系统可能丢弃监听，仅在缺失时补登。
    static void ensure(Context context) {
        if (Backup.enabled(Backup.prefs(context))
                && context.getSystemService(JobScheduler.class).getPendingJob(WATCH) == null)
            configure(context);
    }

    private static void waiting(Context context, boolean all) {
        var prefs = Backup.prefs(context);
        var edit = prefs.edit();
        for (String path : Backup.albums(prefs)) {
            if (all || prefs.getInt(Backup.STATUS + path, Backup.WAIT) == Backup.BUSY)
                edit.remove(Backup.STATUS + path);
        }
        edit.apply();
    }

    static void configure(Context context) {
        generation++;
        var scheduler = context.getSystemService(JobScheduler.class);
        if (!Backup.enabled(Backup.prefs(context))) {
            scheduler.cancel(WATCH);
            again = false;
            scheduler.cancel(RUN);
            return;
        }
        // 保留已经登记的监听，避免设置变化时丢掉正在聚合的媒体事件。
        if (scheduler.getPendingJob(WATCH) == null) watch(context);
        request(context);
    }

    private static void watch(Context context) {
        var trigger = new JobInfo.TriggerContentUri(Uri.parse("content://media/"),
                JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS);
        schedule(context, new JobInfo.Builder(WATCH, new ComponentName(context, BackupJob.class))
                .addTriggerContentUri(trigger).setTriggerContentUpdateDelay(500)
                .setTriggerContentMaxDelay(2000).build());
    }

    static void request(Context context) {
        var prefs = Backup.prefs(context);
        if (!Backup.enabled(prefs)) return;
        if (running) {
            again = true;
            return;
        }
        var job = new JobInfo.Builder(RUN, new ComponentName(context, BackupJob.class));
        if (prefs.getBoolean(Backup.MOBILE, false)) job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        else job.setRequiredNetwork(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build());
        // 用户点击时优先申请加急调度。配额不足时沿用同一网络条件提交普通任务。
        if (Build.VERSION.SDK_INT >= 31 && prefs.getInt(Backup.MODE, Backup.AUTO) != Backup.AUTO) {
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
        Backup.message(Backup.prefs(context), "系统暂时无法安排备份", true);
    }

    @Override public boolean onStartJob(JobParameters params) {
        var prefs = Backup.prefs(this);
        if (!Backup.enabled(prefs)) return false;
        if (params.getJobId() == WATCH) {
            // 内容触发器只执行一次，先重新登记，传输期间的新变化合并到下一轮。
            watch(this);
            // 已排队的任务启动后会读取最新清单，不替换它，也不重置断网或失败退避时间。
            if (!running && getSystemService(JobScheduler.class).getPendingJob(RUN) != null) return false;
            if (!running) waiting(this, true);
            request(this);
            return false;
        }
        running = true;
        again = false;
        int token = generation;
        AtomicBoolean cancel = stopped = new AtomicBoolean();
        WORKER.execute(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            boolean retry = false;
            try {
                retry = new BackupSync(getApplicationContext(), () -> cancel.get() || token != generation).run();
            } catch (Exception failure) {
                if (!cancel.get() && token == generation) {
                    Backup.message(prefs, "备份中断，稍后重试", true);
                    retry = true;
                }
            }
            boolean reschedule = retry;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (cancel.get()) return;
                running = false;
                waiting(this, false);
                jobFinished(params, reschedule && !again);
                if (again) request(this);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (params.getJobId() != RUN) return false;
        if (stopped != null) stopped.set(true);
        waiting(this, false);
        running = false;
        return Backup.enabled(Backup.prefs(this));
    }
}
