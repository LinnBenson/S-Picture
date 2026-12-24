package io.todu.spicture;

import android.app.ActivityManager;
import android.graphics.Bitmap;
import android.os.Process;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** 可见请求优先，附近预读根据吞吐量使用一到三个线程。队列由主线程维护，详情读取不经过这条队列。 */
final class PreviewQueue {
    private static final String THREADS = "networkPreviewThreads";
    static final int MAX_THREADS = 6;
    private final Gallery g;
    private final ArrayDeque<Job> waiting = new ArrayDeque<>();
    private final ArrayDeque<Job> running = new ArrayDeque<>(4);
    private final ArrayDeque<Job> arrivals = new ArrayDeque<>();
    private final ArrayDeque<Job> nearby = new ArrayDeque<>();
    private final android.util.LruCache<String, Failure> failures = new android.util.LruCache<>(128);
    private record Failure(int count, long until) {}
    private final ThreadPoolExecutor writes = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(3), task -> new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                task.run();
            }, "PreviewCache"), (task, pool) -> task.run());
    // 只在写盘期间持有已解码图片，快速返回相册时无需再次访问服务器。
    private record Saving(Bitmap frame, long ticket, ThumbnailStore.Writer writer) {
        // 尚未落盘的位图也会被网格直接读取，清理后不能再命中。
        boolean available() {
            return !writer.invalidated() && CacheCleanup.current(ticket);
        }
    }
    private final ConcurrentHashMap<String, Saving> saving = new ConcurrentHashMap<>();
    private boolean fast;
    private volatile int directory;
    private Media cover;
    private final android.util.LruCache<String, Long> warmMisses = new android.util.LruCache<>(128);

    int directory() { return directory; }

    // 封面只使用扫描已确认的候选项，返回当前目录时仍可继续补建。
    void requestCover(Media item) {
        cover = item;
        if (g.grid != null && g.grid.getAdapter() instanceof Tiles tiles) {
            tiles.refreshViewport();
            g.grid.invalidate();
        }
    }

    private static long now() { return android.os.SystemClock.elapsedRealtime(); }

    // 只弱引用网络线程生成的位图，不持有 Glide 可能回收复用的资源。
    private final android.util.LruCache<String, java.lang.ref.WeakReference<Bitmap>> recent =
            new android.util.LruCache<>(32);
    private long revision = CacheCleanup.revision();

    // 详情页返回列表时，磁盘写入可能尚未结束。
    void remember(Media item, Bitmap frame) {
        if (item.removed) return;
        if (!CacheCleanup.current(revision)) {
            recent.evictAll();
            revision = CacheCleanup.revision();
        }
        failures.remove(item.contentKey());
        recent.put(item.contentKey(), new java.lang.ref.WeakReference<>(frame));
    }

    boolean showRecent(Media item, android.widget.ImageView view) {
        if (!CacheCleanup.current(revision)) {
            recent.evictAll();
            revision = CacheCleanup.revision();
            return false;
        }
        var reference = recent.get(item.contentKey());
        Bitmap bitmap = reference == null ? null : reference.get();
        if (bitmap == null) {
            var pending = saving.get(item.contentKey());
            if (pending != null && pending.available()) bitmap = pending.frame;
        }
        if (bitmap == null || bitmap.isRecycled()) return false;
        view.setImageBitmap(bitmap);
        return true;
    }

    private boolean collecting;
    private long batch;
    private ThreadPoolExecutor workers;
    // 列表和整册补图共用有界线程数，首次提交读取时才会启动线程。
    final ThreadPoolExecutor readers = pool(MAX_THREADS, "PreviewRead");
    private int parallelism, videoLimit;
    private volatile boolean visible;
    final PreviewSlots slots = new PreviewSlots();
    private final java.util.Set<Object> pauses = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private volatile boolean paused;
    private Playback playing;

    void playback(Playback owner, boolean active) {
        if (!active && playing != owner) return;
        playing = active ? owner : null;
        slots.playing(active);
    }
    private Viewer startingVideo;
    private volatile long priorityUntil;
    private volatile long seekUntil;
    private final Runnable restorePreviews = this::start;

    // 跳转只限制新任务的派发，已经开始的可见缩略图不需要重新下载。
    void prioritizeSeek() {
        seekUntil = now() + 1500;
        slots.changed();
        g.root.removeCallbacks(restorePreviews);
        g.root.postDelayed(restorePreviews, 1500);
    }

    // 限制手动批量补图的新任务，不中止正在生成的缩略图。暂停打开时也会自动解除。
    void videoStarting(Viewer viewer, boolean starting) {
        if (starting) {
            startingVideo = viewer;
            priorityUntil = now() + 6000;
        } else if (startingVideo == viewer) {
            startingVideo = null;
            priorityUntil = 0;
        }
        slots.changed();
    }

    boolean videoPriority() {
        return Math.max(priorityUntil, seekUntil) > now();
    }

    // 每次重新显示列表都使用新标记，旧解码任务不能更新新页面。
    static final class Session implements java.util.function.BooleanSupplier {
        volatile boolean ended = true;

        @Override
        public boolean getAsBoolean() { return ended; }
    }

    private volatile Session session = new Session();

    Session session() { return session; }

    void listVisible(boolean shown) {
        if (shown == !session.ended) return;
        if (shown) session = new Session();
        session.ended = !shown;
        update();
    }

    boolean paused() {
        return paused || !visible || session.ended;
    }

    PreviewQueue(Gallery g) {
        this.g = g;
        configure();
    }

    private Job pending(Media item) {
        String id = item.contentKey();
        for (var queue : List.of(running, arrivals, waiting, nearby))
            for (Job job : queue)
                if (!job.cancelled && job.media.contentKey().equals(id)) return job;
        return null;
    }

    private boolean cooling(Media item) {
        var failure = failures.get(item.contentKey());
        return failure != null && now() < failure.until;
    }

    // 多个卡片共用同一版本的读取。预读进入视口时直接提升优先级，不重启网络请求。
    Runnable add(Media media, int edge, String key, Consumer<Bitmap> done) {
        if (cooling(media)) {
            done.accept(null);
            return null;
        }
        Job existing = pending(media);
        Job job = existing != null ? existing : new Job(media, edge, key);
        Consumer<Bitmap> callback = bitmap -> {
            if (media.removed) return;
            if (job.media.duration > 0) media.duration = job.media.duration;
            done.accept(bitmap);
        };
        job.foreground = true;
        job.listeners.add(callback);
        if (!running.contains(job) && !arrivals.contains(job)) {
            nearby.remove(job);
            waiting.remove(job);
            job.batch = collecting ? batch : ++batch;
            if (collecting) arrivals.addLast(job);
            else {
                waiting.addFirst(job);
                start();
            }
        }
        return () -> {
            job.listeners.remove(callback);
            if (!job.listeners.isEmpty()) return;
            arrivals.remove(job);
            waiting.remove(job);
            job.abort();
        };
    }

    void scrolling(boolean value) {
        fast = value;
        if (!value) start();
    }

    // 慢滚时只丢弃尚未开始的预读，已在读取的卡片可以直接转为可见任务。
    void clearQueuedPreviews() {
        nearby.clear();
    }

    void stopNearby() {
        nearby.clear();
        for (Job job : running) if (job.listeners.isEmpty()) job.abort();
    }

    void prefetch(List<Media> items, int width, int ahead) {
        if (paused() || fast || g.floatingViewer != null || g.net.server == null) return;
        nearby.clear();
        for (int i = 0; i < ahead; i++) enqueue(items.get(i), width);
        if (cover != null) enqueue(cover, width);
        for (int i = ahead; i < items.size(); i++) enqueue(items.get(i), width);
        start();
    }

    private void enqueue(Media item, int width) {
        if (item.removed || item.remote == null || cooling(item) || pending(item) != null) return;
        var pending = saving.get(item.contentKey());
        if (pending != null && pending.available()) return;
        Long until = warmMisses.get(item.contentKey());
        if (until != null && now() < until) return;
        var ref = recent.get(item.contentKey());
        if ((ref != null && ref.get() != null) || MediaLoad.previewFile(g, item) != null) return;
        int size = Tiles.remoteEdge(item, width, 0);
        Job job = new Job(item, size, MediaLoad.name(item, size));
        job.cover = item == cover;
        nearby.addLast(job);
    }

    // 同一帧新进入视口的任务整体插队，保持卡片顺序，避免逐个插到队首导致倒序。
    void prioritize(Runnable collect) {
        batch++;
        collecting = true;
        try {
            collect.run();
        } finally {
            collecting = false;
            while (!arrivals.isEmpty()) waiting.addFirst(arrivals.removeLast());
            start();
        }
    }

    void pause(Object owner, boolean value) {
        if (value) pauses.add(owner);
        else pauses.remove(owner);
        boolean blocked = !pauses.isEmpty();
        if (paused == blocked) return;
        paused = blocked;
        update();
    }

    void visible(boolean value) {
        visible = value;
        update();
    }

    private void update() {
        if (paused()) {
            fast = false;
            stopNearby();
            for (Job job : running) {
                job.interrupted = true;
                job.stopRead();
            }
            slots.changed();
        } else start();
    }

    void discard(java.util.Set<Media> removed) {
        for (var item : removed) recent.remove(item.contentKey());
        nearby.removeIf(job -> removed.contains(job.media));
        arrivals.removeIf(job -> removed.contains(job.media));
        waiting.removeIf(job -> removed.contains(job.media));
        for (var job : running) {
            if (!removed.contains(job.media)) continue;
            job.abort();
        }
    }

    void clear() {
        directory++;
        cover = null;
        warmMisses.evictAll();
        fast = false;
        nearby.clear();
        recent.evictAll();
        arrivals.clear();
        waiting.clear();
        for (Job job : running) {
            job.abort();
        }
        running.clear();
        // 切换目录复用同一线程池，尚未退出的旧读取也计入线程上限。
        if (workers != null) workers.getQueue().clear();
    }

    void shutdown() {
        g.root.removeCallbacks(restorePreviews);
        clear();
        writes.shutdown();
        if (workers != null) workers.shutdownNow();
        readers.shutdownNow();
        pauses.clear();
        playing = null;
        paused = false;
    }

    int threadSetting() {
        int value = g.prefs.getInt(THREADS, MAX_THREADS);
        return value >= 0 && value <= MAX_THREADS ? value : 0;
    }

    int automaticThreads() {
        var device = g.getSystemService(ActivityManager.class);
        int cores = Runtime.getRuntime().availableProcessors();
        long heap = Runtime.getRuntime().maxMemory() >> 20;
        if (device.isLowRamDevice() || heap < 192 || cores <= 2) return 2;
        if (cores >= 8 && heap >= 384) return MAX_THREADS;
        return cores >= 6 && heap >= 256 ? 4 : 3;
    }

    void setThreads(int setting) {
        if (setting < 0 || setting > MAX_THREADS) return;
        g.prefs.edit().putInt(THREADS, setting).apply();
        configure();
        if (workers == null) return;
        start();
    }

    private void configure() {
        int setting = threadSetting();
        parallelism = setting == 0 ? automaticThreads() : setting;
        // 高并发时保留图片处理能力，限制同时打开的视频解码器数量。
        videoLimit = Math.min(parallelism, 3);
        slots.resize(parallelism);
    }

    // 首次访问网络缩略图时才创建线程池，不占用目录读取和文件操作的线程。
    private void createWorkers() {
        // 实际并发由共享名额控制，给已取消但尚未退出的系统解码留出有限余量。
        workers = pool(MAX_THREADS, "NetworkPreview");
    }

    private static ThreadPoolExecutor pool(int size, String name) {
        var pool = new ThreadPoolExecutor(size, size, 15, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), task -> new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    task.run();
                }, name));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private void start() {
        if (paused() || g.isDestroyed()) return;
        if (fast || (waiting.isEmpty() && nearby.isEmpty())) return;
        if (workers == null) createWorkers();
        var runtime = Runtime.getRuntime();
        long free = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory();
        int limit = g.net.server == null ? parallelism : g.net.server.previewRate.visible(parallelism);
        // 网络小窗与可见列表共用带宽，给播放留出读取余量。
        if (videoPriority() || (g.floatingViewer != null && g.floatingViewer.videoServer != null)) limit = 1;
        if (free < (24L << 20)) limit = 1;
        else if (free < (48L << 20)) limit = Math.min(limit, 2);
        // 先交接已进入视口的任务，再撤销其余预读，避免同一文件重新连接。
        if (!waiting.isEmpty()) {
            int needed = waiting.size() + running.size() - limit;
            for (Job job : running) {
                if (needed <= 0) break;
                if (job.cancelled) needed--;
                else if (job.listeners.isEmpty()) {
                    job.abort();
                    needed--;
                }
            }
            while (running.size() < limit && !waiting.isEmpty()) {
                Job next = nextJob();
                if (next == null) return;
                submit(next);
            }
            return;
        }
        if (seekUntil > now() || free < (48L << 20) || g.floatingViewer != null || g.net.server == null) return;
        for (Job job : running) if (job.foreground || job.cancelled) return;
        int nearbyLimit = g.net.server.previewRate.nearby(limit);
        if (free < (96L << 20)) nearbyLimit = 1;
        while (running.size() < nearbyLimit && !nearby.isEmpty()) {
            Job job = nearby.removeFirst();
            if (job.media.removed || MediaLoad.previewFile(g, job.media) != null) continue;
            submit(job);
        }
    }

    // 新进入屏幕的批次优先。同一批中尽量让图片和视频都能开始加载。
    private Job nextJob() {
        int videos = 0;
        for (Job job : running) if (job.media.video()) videos++;
        Job next = null;
        for (Job job : waiting) {
            boolean video = job.media.video();
            if (video && videos >= videoLimit) continue;
            if (next == null) next = job;
            if (job.batch != next.batch) break;
            if (running.isEmpty() || (video ? videos == 0 : videos == running.size())) {
                next = job;
                break;
            }
        }
        if (next != null) waiting.remove(next);
        return next;
    }

    private void submit(Job job) {
        running.addLast(job);
        job.interrupted = false;
        job.attempt++;
        var request = new Request(job);
        job.request = request;
        workers.execute(request);
    }

    // 每次重试独立持有读取句柄。取消和正常返回竞争同一个名额，只有先到者可以交付。
    private final class Request implements Runnable {
        final Job job;
        volatile boolean limited;
        final int attempt;
        final boolean video;
        final Session active = session;
        final Server server = g.net.server;
        final int generation = g.net.generation;
        final int folder = directory;
        final ThumbnailStore.Writer writer;
        final AtomicBoolean admitted = new AtomicBoolean();
        final ReadCancellation read = new ReadCancellation(this::stopped);
        final Runnable timeout = this::cancel;
        volatile boolean cancelled;

        Request(Job job) {
            this.job = job;
            attempt = job.attempt;
            video = job.media.video();
            writer = g.thumbnails.previewWriter(job.media, job.key);
        }

        boolean stopped() {
            return cancelled || job.stopped() || job.attempt != attempt;
        }

        void cancel() {
            cancelled = true;
            read.abort();
            slots.changed();
            complete(null);
        }

        private void complete(Bitmap frame) {
            if (!admitted.compareAndSet(true, false)) return;
            g.root.removeCallbacks(timeout);
            slots.release(false, video);
            // 只有正常完成的一方能提交位图，迟到的超时或离屏取消不再撤销本地保存。
            Saving pending = frame != null && !stopped() && CacheCleanup.current(job.ticket)
                    ? new Saving(frame, job.ticket, writer) : null;
            if (pending != null) saving.put(job.media.contentKey(), pending);
            // 即使是主线程发起的取消，也必须等遍历 running 完成后再移除任务。
            g.root.post(() -> finish(job, cancelled ? null : frame));
            if (pending != null) writes.execute(() -> save(pending));
        }

        @Override public void run() {
            Bitmap result = null;
            try {
                if (!slots.enterList(video, this::stopped)) {
                    g.root.post(() -> finish(job, null));
                    return;
                }
                admitted.set(true);
                if (stopped()) return;
                g.root.postDelayed(timeout, PreviewBatch.TIMEOUT_MS);
                if (stopped()) return;
                limited = !job.foreground && !job.cover;
                result = RemotePreview.decode(g, server, job.media, job.edge, read,
                        () -> job.foreground || job.cover, readers);
                // 可见缩略图在解码线程提前提交纹理，预读图片等真正显示时再上传。
                if (result != null && job.foreground && !stopped()) result.prepareToDraw();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                g.root.post(() -> finish(job, null));
            } catch (RuntimeException | OutOfMemoryError | LinkageError unavailable) {
                // 解码失败仍需归还名额。
            } finally {
                complete(result);
            }
        }

        private void save(Saving pending) {
            // 已完成的缩略图属于文件版本，不属于当前页面。封面仍须匹配原来的页面。
            var item = job.media;
            try {
                writer.savePreview(pending.frame, () -> item.removed || pending.frame.isRecycled()
                        || !CacheCleanup.current(pending.ticket));
                if (item.autoCoverAlbum != null && !active.ended && !paused() && !stopped()
                        && folder == directory && g.net.generation == generation
                        && CacheCleanup.current(pending.ticket)) NetworkCover.usePreview(g, item);
            } finally {
                saving.remove(item.contentKey(), pending);
            }
        }
    }

    private void finish(Job job, Bitmap frame) {
        if (!running.remove(job)) return;
        boolean limited = job.request.limited;
        job.request = null;
        if (!job.media.removed && !job.cancelled && !g.isDestroyed()) {
            // 预读在用完小额预算的同时进入视口，按可见请求再试一次。
            if (frame == null && job.foreground && limited) job.interrupted = true;
            if (job.interrupted) {
                // 取消后返回的旧帧不能交付给新一轮列表，仍有订阅时重新调度。
                waiting.addFirst(job);
            } else {
                if (frame != null && CacheCleanup.current(job.ticket)) {
                    job.media.previewRatio = (float) frame.getHeight() / frame.getWidth();
                    remember(job.media, frame);
                    if (cover == job.media && g.net.folders.inside())
                        g.net.folderPreview.remember(g, job.media);
                } else if (frame == null && job.listeners.isEmpty()) {
                    // 未命中预读预算不影响用户滚动到该文件时的正常加载。
                    warmMisses.put(job.media.contentKey(), now() + 60000L);
                } else if (frame == null) {
                    String key = job.media.contentKey();
                    Failure old = failures.get(key);
                    int count = old == null ? 0 : Math.min(5, old.count + 1);
                    failures.put(key, new Failure(count, now() + (3000L << count)));
                }
                for (var listener : List.copyOf(job.listeners)) listener.accept(frame);
                job.listeners.clear();
            }
        }
        start();
    }

    private final class Job {
        final Media media;
        final int edge;
        final String key;
        long batch;
        boolean cover;
        final long ticket = CacheCleanup.revision();
        final ArrayList<Consumer<Bitmap>> listeners = new ArrayList<>(1);
        volatile boolean cancelled, interrupted, foreground;
        // 重试会复用订阅对象，旧线程完成时还需核对本次调度序号。
        volatile int attempt;
        Request request;

        Job(Media media, int edge, String key) {
            this.media = media;
            this.edge = edge;
            this.key = key;
        }

        void abort() {
            cancelled = true;
            stopRead();
        }

        void stopRead() {
            if (request != null) request.cancel();
        }

        boolean stopped() {
            return media.removed || cancelled || interrupted || Thread.currentThread().isInterrupted();
        }
    }
}
