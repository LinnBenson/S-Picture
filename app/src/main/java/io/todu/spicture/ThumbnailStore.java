package io.todu.spicture;

import android.content.Context;
import android.graphics.Bitmap;

import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation;
import com.bumptech.glide.load.resource.bitmap.TransformationUtils;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 仅管理应用缓存目录中的缩略图和同尺寸无损显示图。文件名不包含网络地址、账号、口令或原始路径。 */
final class ThumbnailStore {
    private static final String LIMIT_KEY = "thumbnailLimitMiB";
    private static final int[] LIMITS = {100, 300, 500, 1024, 2048, 5120};
    private static final int DEFAULT_MB = 2048;
    private static final long DAY = 86400000L;
    private static final long MAX_AGE = 30 * DAY;

    private static long age(String key) {
        return display(key) ? 14 * DAY : MAX_AGE;
    }
    private final Context context;
    private volatile long limit = (long) DEFAULT_MB << 20;
    private final LinkedHashMap<String, Entry> files = new LinkedHashMap<>(64, .75f, true);
    // 主线程只读此表，磁盘扫描、排序和清理只串行化后台写入。
    private final ConcurrentHashMap<String, Entry> lookup = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> revisions = new ConcurrentHashMap<>();
    // 自动任务可能跨过目录扫描。单独跟踪其文件版本，解码中止时不持有任务或位图。
    private final Set<PendingPreview> pending = Collections.newSetFromMap(new WeakHashMap<>());

    private static final class PendingPreview {
        final Media item;
        volatile boolean invalid;

        PendingPreview(Media item) {
            this.item = item;
        }
    }

    private List<PendingPreview> pending(String scope) {
        var result = new ArrayList<PendingPreview>();
        synchronized (pending) {
            for (var preview : pending)
                if (scope.equals(preview.item.scope)) result.add(preview);
        }
        return result;
    }

    private long bytes, displayBytes;
    private long measuredAt;
    private boolean needsMeasure;

    private void deleteCached(File file) {
        if (!file.delete() && file.exists()) needsMeasure = true;
    }
    private static final long DISPLAY_LIMIT = 32L << 20;

    static String displayKey(Media m, int w, int h) {
        // 旧版可能已把小图放大到窗口尺寸，大图仍复用原来的缓存。
        String prefix = m.width < w && m.height < h ? ".display-inside-" : ".display-";
        return m.contentKey() + prefix + w + "x" + h + ".sealed.thumb";
    }

    private static boolean display(String key) {
        return key.contains(".display-");
    }

    private void subtract(Entry entry) {
        String name = entry.file.getName();
        lookup.remove(name.substring(name.indexOf('~') + 1), entry);
        bytes -= entry.length;
        if (display(entry.file.getName())) displayBytes -= entry.length;
    }

    private File directory;

    private record Entry(File file, long length, long created, long duration, float ratio, String folder) {}

    ThumbnailStore(Context context) {
        this.context = context;
    }

    static String[] limitLabels() {
        var labels = new String[LIMITS.length];
        for (int i = 0; i < LIMITS.length; i++) {
            int mb = LIMITS[i];
            labels[i] = mb < 1024 ? mb + " MB" : (mb / 1024) + " GB";
        }
        return labels;
    }

    int limitIndex() {
        return Arrays.binarySearch(LIMITS, (int) (limit >> 20));
    }

    // 在第一次读取磁盘索引之前恢复上限，避免启动期间误淘汰缓存。
    void restoreLimit(android.content.SharedPreferences prefs) {
        int mb = prefs.getInt(LIMIT_KEY, DEFAULT_MB);
        if (Arrays.binarySearch(LIMITS, mb) >= 0) limit = (long) mb << 20;
    }

    void setLimit(android.content.SharedPreferences prefs, int index) {
        int mb = LIMITS[index];
        limit = (long) mb << 20;
        prefs.edit().putInt(LIMIT_KEY, mb).apply();
    }

    // 在后台持锁清理，始终使用最近一次选择的容量。
    synchronized void enforceLimit() {
        open();
        trim();
    }

    static String hash(String value) {
        try {
            var digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(
                    digest,
                    android.util.Base64.NO_WRAP
                            | android.util.Base64.URL_SAFE
                            | android.util.Base64.NO_PADDING);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    // 只在后台建索引，旧版明文缓存按需重新生成。
    synchronized void open() {
        if (directory != null) return;
        directory = new File(context.getCacheDir(), "sp-thumbnails-v1");
        directory.mkdirs();
        File[] existing = directory.listFiles();
        if (existing == null) {
            needsMeasure = true;
            return;
        }
        measuredAt = android.os.SystemClock.elapsedRealtime();
        long now = System.currentTimeMillis();

        for (File file : existing) {
            if (file.getName().endsWith(".part")) {
                if (!CacheParts.remove(file, false) || file.exists()) needsMeasure = true;
                continue;
            }
            if (!file.getName().endsWith(".thumb")) continue;
            try {
                // 一次读取长度和修改时间，避免每个文件重复查询四次。
                var stat = android.system.Os.stat(file.getPath());
                long created = stat.st_mtime * 1000L;
                if (!file.getName().endsWith(".sealed.thumb") || created < now - age(file.getName()) || stat.st_size == 0) {
                    deleteCached(file);
                    continue;
                }
                register(file, stat.st_size, created);
            } catch (android.system.ErrnoException missing) {
                // 系统可能在扫描期间回收缓存。
            }
        }
        // 文件系统的枚举顺序不代表时间，重启后优先淘汰较旧的缓存。
        if (files.size() > 1) {
            var sorted = new ArrayList<>(files.entrySet());
            sorted.sort(Comparator.comparingLong(e -> e.getValue().created));
            files.clear();
            for (var pair : sorted) files.put(pair.getKey(), pair.getValue());
        }
        trim();
    }

    private void register(File file, long length, long created) {
        String name = file.getName();
        int marker = name.indexOf('~');
        long duration = 0;
        float ratio = 0;
        String folder = null;
        if (marker > 0) {
            try {
                // 网络缩略图用同一条索引保存时长和比例，随缓存一起失效。
                int split = name.indexOf('@');
                if (split > 0 && split < marker) {
                    int suffix = name.indexOf('@', split + 1);
                    if (suffix > split && suffix < marker) folder = name.substring(suffix + 1, marker);
                    ratio = Integer.parseInt(name.substring(split + 1, folder == null ? marker : suffix)) / 100000f;
                    duration = Long.parseLong(name.substring(0, split));
                } else duration = Long.parseLong(name.substring(0, marker));
            } catch (NumberFormatException invalid) {
                deleteCached(file);
                return;
            }
            name = name.substring(marker + 1);
        }
        var entry = new Entry(file, length, created, duration, ratio, folder);
        var old = files.put(name, entry);
        if (old != null && !old.file.equals(file)) deleteCached(old.file);
        if (old != null) subtract(old);
        lookup.put(name, entry);
        bytes += entry.length;
        if (display(name)) displayBytes += entry.length;
    }

    private void trim() {
        if (bytes > limit || displayBytes > Math.min(limit, DISPLAY_LIMIT)) flushHits();
        if (displayBytes > Math.min(limit, DISPLAY_LIMIT)) trim(true);
        if (bytes > limit) trim(false);
    }

    private void trim(boolean onlyDisplay) {
        var it = files.values().iterator();
        while ((onlyDisplay ? displayBytes > Math.min(limit, DISPLAY_LIMIT) : bytes > limit)
                && it.hasNext()) {
            var victim = it.next();
            if (onlyDisplay && !display(victim.file.getName())) continue;
            it.remove();
            subtract(victim);
            deleteCached(victim.file);
        }
    }

    private static boolean cacheFile(String name) {
        return name.endsWith(".thumb") || name.endsWith(".part");
    }

    // 日常直接使用索引。系统可能自行回收文件，长时间运行或删除失败后再核对磁盘。
    void measure(java.util.function.ObjLongConsumer<Boolean> add) {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (this) {
            open();
            if (!needsMeasure && now - measuredAt < CacheCleanup.PERIOD
                    && bytes >= displayBytes && displayBytes >= 0) {
                add.accept(false, bytes - displayBytes);
                add.accept(true, displayBytes);
                return;
            }
        }
        // 磁盘校准不持有索引锁，避免阻塞缩略图写入。
        File[] cached = directory.listFiles();
        if (cached == null) return;
        long total = 0, previews = 0;
        for (var file : cached) {
            String name = file.getName();
            if (!cacheFile(name) || !file.isFile()) continue;
            long size = file.length();
            total += size;
            if (display(name)) previews += size;
        }
        // 系统回收后按刚才的目录快照移除失效索引，避免以后每次进设置都重新扫描。
        boolean missing;
        synchronized (this) {
            missing = total < bytes;
        }
        if (missing) {
            var present = new HashSet<>(Arrays.asList(cached));
            for (var entry : lookup.values()) {
                if (present.contains(entry.file) || entry.file.exists()) continue;
                synchronized (this) {
                    String name = entry.file.getName();
                    String key = name.substring(name.indexOf('~') + 1);
                    if (lookup.get(key) == entry && files.remove(key, entry)) subtract(entry);
                }
            }
        }
        synchronized (this) {
            needsMeasure = total != bytes || previews != displayBytes;
            measuredAt = now;
        }
        add.accept(false, total - previews);
        add.accept(true, previews);
    }

    // 长时间不重启也回收过期条目，按访问顺序优先清掉冷数据。
    synchronized void expire() {
        // 首次建索引时已经检查了过期文件和临时文件。
        if (directory == null) {
            open();
            return;
        }
        flushHits();
        long now = System.currentTimeMillis();
        File[] parts = directory.listFiles((dir, name) -> name.endsWith(".part"));
        if (parts != null) for (File part : parts) CacheParts.remove(part, false);
        var entries = files.values().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if (entry.created >= now - age(entry.file.getName())) continue;
            subtract(entry);
            entries.remove();
            deleteCached(entry.file);
        }
    }

    synchronized boolean clearCache() {
        open();
        // 清理前已提交的写入不能在清理后重新登记。
        revisions.replaceAll((scope, value) -> value + 1);
        synchronized (pending) {
            for (var preview : pending) preview.invalid = true;
        }
        files.clear();
        lookup.clear();
        synchronized (hits) { hits.clear(); }
        bytes = displayBytes = 0;
        needsMeasure = !CacheCleanup.remove(directory, ThumbnailStore::cacheFile);
        measuredAt = android.os.SystemClock.elapsedRealtime();
        return !needsMeasure;
    }

    private static final int[] REMOTE_EDGES = {512, 256, 1024};

    // 批量扫描在后台核对文件是否仍在，不给整个相册的旧缩略图续期。
    boolean hasPreview(Media item) {
        long cutoff = System.currentTimeMillis() - MAX_AGE;
        for (int edge : REMOTE_EDGES) {
            Entry hit = lookup.get(MediaLoad.name(item, edge));
            if (hit != null && hit.created >= cutoff && hit.file.length() == hit.length) return true;
        }
        return false;
    }

    // 布局前只查询内存索引，不触发磁盘续期和网络访问。
    void restoreRatio(Media item) {
        long cutoff = System.currentTimeMillis() - MAX_AGE;
        for (int edge : REMOTE_EDGES) {
            Entry hit = lookup.get(MediaLoad.name(item, edge));
            if (hit == null || hit.created < cutoff || hit.ratio <= 0) continue;
            item.previewRatio = hit.ratio;
            item.ratioKnown = true;
            return;
        }
    }

    // 目录卡直接使用命中缩略图的尺寸，不必等图片解码后再调整列高。
    float cachedRatio(String name) {
        Entry hit = lookup.get(name);
        return hit == null ? 0 : hit.ratio;
    }

    // 每个目录只追溯一次父链。蓄水池抽样无需保留全部候选文件。
    FolderPreview.Preview randomPreview(String scope, String root, android.content.SharedPreferences parents) {
        open();
        String prefix = scope + ".";
        var matches = new HashMap<String, Boolean>();
        matches.put(root, true);
        var random = java.util.concurrent.ThreadLocalRandom.current();
        long cutoff = System.currentTimeMillis() - MAX_AGE;
        Entry selected = null;
        int count = 0;
        for (var pair : lookup.entrySet()) {
            Entry entry = pair.getValue();
            if (entry.folder == null || entry.created < cutoff || !pair.getKey().startsWith(prefix)
                    || display(pair.getKey())) continue;
            boolean inside = matches.computeIfAbsent(entry.folder, folder -> {
                while ((folder = parents.getString(folder, null)) != null) {
                    Boolean known = matches.get(folder);
                    if (known != null) return known;
                }
                return false;
            });
            if (inside && random.nextInt(++count) == 0) {
                if (entry.file.isFile()) selected = entry;
                else count--;
            }
        }
        return selected == null ? null : new FolderPreview.Preview(selected.file, selected.ratio);
    }

    File find(String name, Media item) {
        Entry hit = lookup.get(name);
        long now = System.currentTimeMillis();
        if (hit == null || hit.created < now - age(name)) return null;
        // 只在内存里记录访问顺序，不让滚动等待磁盘清理锁。
        synchronized (hits) {
            hits.put(name, hit);
        }
        if (context instanceof Gallery g && flushPending.compareAndSet(false, true))
            g.root.postDelayed(() -> {
                flushPending.set(false);
                if (!g.io.isShutdown()) g.io.execute(this::flushHits);
            }, 1000);
        if (item != null && item.video() && hit.duration > 0) item.duration = hit.duration;
        return hit.file;
    }

    private final LinkedHashMap<String, Entry> hits = new LinkedHashMap<>(32, .75f, true);
    private final java.util.concurrent.atomic.AtomicBoolean flushPending = new java.util.concurrent.atomic.AtomicBoolean();

    // 同一批命中只续期一次，磁盘时间每天最多写一次。
    private synchronized void flushHits() {
        Map<String, Entry> batch;
        synchronized (hits) {
            if (hits.isEmpty()) return;
            batch = new LinkedHashMap<>(hits);
            hits.clear();
        }
        long now = System.currentTimeMillis();
        for (var pair : batch.entrySet()) {
            String name = pair.getKey();
            Entry hit = pair.getValue();
            if (lookup.get(name) != hit) continue;
            files.get(name);
            if (now - hit.created < DAY || !hit.file.setLastModified(now)) continue;
            var fresh = new Entry(hit.file, hit.length, now, hit.duration, hit.ratio, hit.folder);
            files.put(name, fresh);
            lookup.put(name, fresh);
        }
    }

    void discard(File file) {
        if (context instanceof Gallery g && !g.io.isShutdown()) g.io.execute(() -> removeFile(file));
    }

    private synchronized void removeFile(File file) {
        String name = file.getName();
        String key = name.substring(name.indexOf('~') + 1);
        Entry entry = files.get(key);
        if (entry != null && entry.file == file) removeKey(key);
    }

    void discard(String name) {
        var entry = lookup.get(name);
        if (entry != null) discard(entry.file);
    }

    private void removeKey(String name) {
        var entry = files.remove(name);
        if (entry != null) {
            subtract(entry);
            deleteCached(entry.file);
        }
    }

    // 已确认删除的项目不依赖目录扫描完整性，也不能被后续刷新取消。
    synchronized void removeItems(String scope, Set<String> ids) {
        open();
        for (var preview : pending(scope))
            if (ids.contains(preview.item.thumbnailId())) preview.invalid = true;
        String prefix = scope + ".";
        var it = files.entrySet().iterator();
        while (it.hasNext()) {
            var pair = it.next();
            String name = pair.getKey();
            if (!name.startsWith(prefix)) continue;
            int end = name.indexOf('.', prefix.length());
            if (end < 0 || !ids.contains(name.substring(0, end))) continue;
            var entry = pair.getValue();
            it.remove();
            subtract(entry);
            deleteCached(entry.file);
        }
    }

    record ClearResult(int deleted, int failed) {}

    // 旧缩略图只存了文件标识。仅在本相册仍有这类条目时才需要读取目录。
    synchronized boolean needsFolderListing(String scope) {
        open();
        String prefix = scope + ".";
        for (var pair : files.entrySet()) {
            if (pair.getValue().folder == null && pair.getKey().startsWith(prefix)
                    && !display(pair.getKey())) return true;
        }
        return false;
    }

    // 同一相册的各级目录共用来源前缀。保留查看大图时生成的窗口预览。
    synchronized ClearResult clearThumbnails(String scope, String path, Set<String> fileIds) {
        open();
        // 目录标识在写入时已记录，按完整路径匹配，避免误清同名目录。
        String folder = path == null ? null : hash(path);
        if (path == null) revisions.merge(scope, 1L, Long::sum);
        for (var preview : pending(scope))
            if (path == null || path.equals(preview.item.path)) preview.invalid = true;
        String prefix = scope + ".";
        int deleted = 0, failed = 0;
        var it = files.entrySet().iterator();
        while (it.hasNext()) {
            var pair = it.next();
            if (!pair.getKey().startsWith(prefix) || display(pair.getKey())) continue;
            var entry = pair.getValue();
            if (folder != null && !folder.equals(entry.folder)) {
                if (entry.folder != null || fileIds.isEmpty()) continue;
                String name = pair.getKey();
                int end = name.indexOf('.', prefix.length());
                if (end < 0 || !fileIds.contains(name.substring(0, end))) continue;
            }
            if (entry.file.delete()) deleted++;
            else if (entry.file.exists()) {
                failed++;
                continue;
            }
            it.remove();
            subtract(entry);
        }
        return new ClearResult(deleted, failed);
    }

    // 只有成功读完该来源后才做差集。部分授权不能把未查到的媒体当作已删除。
    void schedule(
            java.util.concurrent.Executor io, String scope, List<Media> items, boolean complete) {
        schedule(io, scope, items, complete, Set.of());
    }

    void schedule(java.util.concurrent.Executor io, String scope, List<Media> items,
                  boolean complete, Set<String> listed) {
        long revision = revisions.merge(scope, 1L, Long::sum);
        io.execute(() -> reconcile(scope, items, complete, revision, listed));
    }

    private void reconcile(String scope, List<Media> items, boolean complete, long revision, Set<String> listed) {
        open();
        Set<String> folders = new HashSet<>();
        for (String path : listed) folders.add(hash(path));
        Set<String> tracked = new HashSet<>();
        var writing = pending(scope);
        for (var preview : writing) tracked.add(preview.item.thumbnailId());
        synchronized (this) {
            for (String key : files.keySet()) {
                if (!key.startsWith(scope + ".")) continue;
                int end = key.indexOf('.', scope.length() + 1);
                if (end > 0) tracked.add(key.substring(0, end));
            }
        }
        Map<String, String> versions = new HashMap<>();
        for (var item : items) {
            if (tracked.isEmpty()) break;
            if (!scope.equals(item.scope) || !tracked.remove(item.thumbnailId())) continue;
            versions.put(item.thumbnailId(), item.trash ? "" : item.contentKey());
        }
        synchronized (this) {
            if (revisions.get(scope) != revision) return;
            // 扫描结束并不代表照片已变更。只拦截已换版或确认从本次扫描目录消失的文件。
            for (var preview : writing) {
                var item = preview.item;
                var current = versions.get(item.thumbnailId());
                if (current == null ? complete || listed.contains(item.path) : !current.equals(item.contentKey()))
                    preview.invalid = true;
            }
            flushHits();
            long now = System.currentTimeMillis();
            var it = files.entrySet().iterator();
            while (it.hasNext()) {
                var pair = it.next();
                String name = pair.getKey();
                boolean expired = pair.getValue().created < now - age(name);
                if (!expired) {
                    if (!name.startsWith(scope + ".")) continue;
                    int split = name.indexOf('.', scope.length() + 1);
                    if (split < 0) continue;
                    String id = name.substring(0, split);
                    var current = versions.get(id);
                    if (current == null) {
                        // 老缓存缺少目录摘要，只有完整扫描整个相册时才能判定其已失效。
                        if (!tracked.contains(id) || (!complete && !folders.contains(pair.getValue().folder))) continue;
                    } else if (!current.isEmpty() && name.startsWith(current + ".")) continue;
                }
                subtract(pair.getValue());
                deleteCached(pair.getValue().file);
                it.remove();
            }
        }
    }

    Writer writer(Media item, String name) {
        String scope = item.scope;
        return new Writer(this, item, scope, name, revisions.computeIfAbsent(scope, k -> 0L));
    }

    Writer previewWriter(Media item, String name) {
        var writer = writer(item, name);
        writer.preview = new PendingPreview(item);
        synchronized (pending) {
            pending.add(writer.preview);
        }
        return writer;
    }

    // 压缩在后台执行，回收站或目录变动后拒绝旧任务回写。
    private void persist(Writer job, Bitmap bitmap, java.util.function.BooleanSupplier cancelled) {
        if (job.item.removed || cancelled.getAsBoolean()) return;
        open();
        File temp = null;
        try {
            temp = CacheParts.create("thumb-", "", directory);
            long duration = job.item.duration;
            String prefix = duration > 0 ? duration + "~" : "";
            boolean remoteTile = job.item.remote != null && !display(job.name);
            if (remoteTile)
                prefix = duration + "@" + Math.round(100000f * bitmap.getHeight() / bitmap.getWidth())
                            + "@" + hash(job.item.path) + "~";
            File dest = new File(directory, prefix + job.name);
            try (OutputStream out = new BufferedOutputStream(CacheCipher.output(temp, dest))) {
                if (remoteTile) {
                    if (!PreviewEncoding.write(bitmap, job.item.remote, job.item.video(),
                            job.cover || job.item.autoCoverAlbum != null, out)) return;
                } else {
                    Bitmap.CompressFormat format = display(job.name) || (!job.item.video() && bitmap.hasAlpha())
                            ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
                    if (!bitmap.compress(format, 92, out)) return;
                }
            }
            synchronized (this) {
                if (job.item.removed || cancelled.getAsBoolean()) return;
                if (job.preview != null ? job.preview.invalid
                        : revisions.getOrDefault(job.scope, 0L) != job.revision) return;
                if (!CacheCleanup.publish(job.ticket, temp, dest)) return;
                register(dest, dest.length(), System.currentTimeMillis());
                trim();
            }
            if (remoteTile) RandomFolderCover.remember(context, job.scope, job.item.path);
        } catch (IOException | RuntimeException ignored) {
            // 缓存空间不足不影响当前图片展示。
        } finally {
            CacheParts.finish(temp);
        }
    }

    static final class Writer extends BitmapTransformation {
        private final ThumbnailStore store;
        private final Media item;
        private final String scope, name;
        private final long revision;
        private PendingPreview preview;
        private final long ticket = CacheCleanup.revision();

        Writer(ThumbnailStore store, Media item, String scope, String name, long revision) {
            this.store = store;
            this.item = item;
            this.scope = scope;
            this.name = name;
            this.revision = revision;
        }

        private java.util.function.BooleanSupplier cancelled = () -> false;

        private boolean cover;

        // 新建网络相册时，同一帧会同时用作封面和列表缩略图。
        Writer forCover() {
            cover = true;
            return this;
        }

        Writer during(PreviewQueue.Session session) {
            cancelled = session;
            return this;
        }

        boolean invalidated() {
            return preview != null && preview.invalid;
        }

        void savePreview(Bitmap bitmap, java.util.function.BooleanSupplier cancelled) {
            try {
                if (!invalidated()) store.persist(this, bitmap, cancelled);
            } finally {
                if (preview != null) synchronized (store.pending) {
                    store.pending.remove(preview);
                }
            }
        }

        void saveDisplay(Bitmap bitmap) {
            if (display(name)) store.persist(this, bitmap, () -> false);
        }

        @Override
        protected Bitmap transform(BitmapPool pool, Bitmap bitmap, int width, int height) {
            var scaled = TransformationUtils.centerInside(pool, bitmap, width, height);
            store.persist(this, scaled, cancelled);
            return scaled;
        }

        @Override
        public void updateDiskCacheKey(MessageDigest digest) {
            digest.update(name.getBytes(CHARSET));
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Writer w && name.equals(w.name);
        }

        @Override
        public int hashCode() {
            return name.hashCode();
        }
    }
}
