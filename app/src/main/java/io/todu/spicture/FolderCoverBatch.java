package io.todu.spicture;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

/** 复用批量生成的目录页，平铺范围内不产生目录卡。 */
final class FolderCoverBatch {
    static final class Sample {
        int count;
        String id;

        Sample(int count, String id) {
            this.count = count;
            this.id = id;
        }

        void add(int weight, String candidate) {
            count += weight;
            if (ThreadLocalRandom.current().nextInt(count) < weight) id = candidate;
        }
    }

    private record Change(String path, String saved, String id, FolderPreview.Preview copy, boolean preferred) {}
    private final java.util.ArrayList<Change> pending = new java.util.ArrayList<>();
    private final Gallery g;
    private final String album, scope, root;
    private final int depth;
    private final Map<String, Sample> samples;
    private final long ticket;
    private final BooleanSupplier stopped;

    FolderCoverBatch(Gallery g, String album, String scope, String root, Map<String, Sample> samples,
                     long ticket, BooleanSupplier stopped) {
        this.g = g;
        this.album = album;
        this.scope = scope;
        this.root = root;
        this.samples = samples;
        this.ticket = ticket;
        this.stopped = stopped;
        depth = ScanRange.saved(g, album);
    }

    boolean includes(DirectoryScan.Page page) {
        return depth != ScanRange.ALL && page.level() > depth;
    }

    // 父目录先于子目录处理。只为缺封面的纯目录保留一个样本，不重复遍历缩略图库。
    void collect(String path, DirectoryScan.Page page) {
        if (stopped.getAsBoolean()) return;
        String key = FolderPreview.slot(scope, path);
        String saved = g.prefs.getString(key, null);
        var existing = FolderPreview.lookup(g, scope, saved);
        boolean missing = existing == null || !existing.file().isFile();
        if (page.media().isEmpty()) {
            if (missing && !page.children().isEmpty()) samples.put(path, new Sample(0, ""));
            return;
        }
        if (!missing && samples.isEmpty()) return;
        Media first = null;
        boolean preferred = false;
        var local = new Sample(0, "");
        for (Media item : page.media()) {
            if (stopped.getAsBoolean()) return;
            boolean matches = saved != null && saved.startsWith(item.thumbnailId() + ".");
            if (matches) preferred = true;
            if (!g.thumbnails.hasPreview(item)) continue;
            if (!samples.isEmpty()) local.add(1, item.contentKey());
            if (matches || !preferred && (first == null || item.time > first.time)) first = item;
        }
        if (missing && first != null && (!preferred || saved.startsWith(first.thumbnailId() + ".")))
            publish(path, saved, first.contentKey(), null, preferred);
        if (local.count == 0) return;
        // 按各目录实际可用的缩略图数量加权，避免小目录被过度抽中。
        for (int end = path.lastIndexOf('/', path.length() - 2); end >= root.length();
                end = path.lastIndexOf('/', end - 1)) {
            Sample parent = samples.get(path.substring(0, end + 1));
            if (parent != null) parent.add(local.count, local.id);
        }
    }

    void finish() {
        if (depth == ScanRange.ALL) return;
        for (var entry : samples.entrySet()) {
            if (stopped.getAsBoolean()) break;
            if (entry.getValue().count == 0) continue;
            String path = entry.getKey();
            String saved = g.prefs.getString(FolderPreview.slot(scope, path), null);
            var existing = FolderPreview.lookup(g, scope, saved);
            if (existing != null && existing.file().isFile()) continue;
            var preview = FolderPreview.lookup(g, scope, entry.getValue().id);
            if (preview == null) continue;
            String id = RandomFolderCover.duplicate(g, preview.file(), ticket);
            if (id != null) publish(path, saved, id, preview, false);
        }
        flush();
    }

    // 与手动选图在主线程串行提交，任务取消或用户已更换封面时丢弃临时副本。
    private void publish(String path, String saved, String id, FolderPreview.Preview copy, boolean preferred) {
        pending.add(new Change(path, saved, id, copy, preferred));
        if (pending.size() >= 32) flush();
    }

    void flush() {
        if (pending.isEmpty()) return;
        var changes = java.util.List.copyOf(pending);
        pending.clear();
        g.runOnUiThread(() -> {
            boolean active = !stopped.getAsBoolean() && !g.isDestroyed() && scope.equals(g.net.cacheScope(album));
            var edit = g.prefs.edit();
            var updated = new java.util.HashSet<String>();
            for (var change : changes) {
                String key = FolderPreview.slot(scope, change.path());
                if (!active || !Objects.equals(change.saved(), g.prefs.getString(key, null))) {
                    if (change.copy() != null) RandomFolderCover.remove(g, change.id());
                    continue;
                }
                FolderPreview.install(g, edit, key, change.id(), change.copy(), change.preferred());
                updated.add(change.path());
            }
            if (updated.isEmpty()) return;
            edit.apply();
            if (album.equals(g.album) && g.grid != null && g.grid.getAdapter() instanceof Tiles tiles) {
                // 目录行在媒体之前，避免逐个封面遍历完整相册。
                for (int i = 0; i < tiles.rows.size(); i++) {
                    String path = tiles.rows.get(i).key();
                    if (path == null) break;
                    if (updated.contains(path)) tiles.notifyItemChanged(i);
                }
            }
        });
    }
}
