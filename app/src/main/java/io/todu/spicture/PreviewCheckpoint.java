package io.todu.spicture;

import java.io.*;
import java.util.LinkedHashSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 保存待处理目录和纯目录的抽样进度。文件版本由恢复时的目录列表提供，已落盘的缩略图就是文件级完成记录。 */
final class PreviewCheckpoint {
    private static android.content.SharedPreferences queue(Gallery g) {
        return g.getSharedPreferences("preview-queue", android.content.Context.MODE_PRIVATE);
    }

    static boolean hasTasks(Gallery g) {
        return !queue(g).getAll().isEmpty();
    }
    private static final long TTL = TimeUnit.DAYS.toMillis(7);
    private final Gallery g;
    private final String key, scope;
    private final long ticket;
    private final File target;
    final LinkedHashSet<String> paths = new LinkedHashSet<>();
    final java.util.Map<String, FolderCoverBatch.Sample> samples = new java.util.HashMap<>();
    int folders, generated, failed, skipped;

    PreviewCheckpoint(Gallery g, String key, String scope, long ticket) {
        this.g = g;
        this.key = key;
        this.scope = scope;
        this.ticket = ticket;
        target = file(g, key);
    }

    private static File file(Gallery g, String key) {
        return new File(g.getCacheDir(), "dir-index-progress-" + ThumbnailStore.hash(key) + ".sealed");
    }

    static void mark(Gallery g, String key) {
        queue(g).edit().putLong(ThumbnailStore.hash(key), System.currentTimeMillis()).apply();
    }

    static boolean pending(Gallery g, String key) {
        long since = queue(g).getLong(ThumbnailStore.hash(key), 0);
        if (since == 0) return false;
        long age = System.currentTimeMillis() - since;
        if (age >= 0 && age < TTL) return true;
        clear(g, key);
        return false;
    }

    static void clear(Gallery g, String key) {
        synchronized (CacheCleanup.class) {
            queue(g).edit().remove(ThumbnailStore.hash(key)).apply();
            file(g, key).delete();
        }
    }

    void load(String root) {
        paths.add(root);
        if (!target.isFile() || System.currentTimeMillis() - target.lastModified() > TTL) return;
        try (var in = new DataInputStream(new BufferedInputStream(CacheCipher.input(target)))) {
            if (!scope.equals(in.readUTF()) || !root.equals(in.readUTF())) return;
            int visited = in.readInt(), count = in.readInt(), errors = in.readInt(), unread = in.readInt();
            int remaining = in.readInt();
            if (remaining < 1 || remaining > 500000) return;
            var restored = new LinkedHashSet<String>();
            for (int i = 0; i < remaining; i++) {
                String path = in.readUTF();
                if (!path.startsWith(root) || !path.endsWith("/")) return;
                if (Server.hiddenDirectory(path)) continue;
                restored.add(path);
            }
            int size = in.readInt();
            if (size < 0 || size > 500000) return;
            var picks = new java.util.HashMap<String, FolderCoverBatch.Sample>();
            for (int i = 0; i < size; i++) {
                String path = in.readUTF();
                int total = in.readInt();
                String id = in.readUTF();
                if (!path.startsWith(root) || Server.hiddenDirectory(path) || total < 0) return;
                picks.put(path, new FolderCoverBatch.Sample(total, id));
            }
            if (in.read() != -1) return;
            samples.putAll(picks);
            paths.clear();
            paths.addAll(restored);
            folders = visited;
            generated = count;
            failed = errors;
            skipped = unread;
        } catch (IOException | RuntimeException invalid) {
            // 检查点不可读时从根目录补缺，不复用半份队列。
        }
    }

    void save(String root, BooleanSupplier stopped) {
        if (paths.isEmpty() || stopped.getAsBoolean()) return;
        File temp = null;
        try {
            temp = CacheParts.create("dir-index-progress-", "", g.getCacheDir());
            try (var out = new DataOutputStream(new BufferedOutputStream(CacheCipher.output(temp, target)))) {
                out.writeUTF(scope);
                out.writeUTF(root);
                out.writeInt(folders);
                out.writeInt(generated);
                out.writeInt(failed);
                out.writeInt(skipped);
                out.writeInt(paths.size());
                for (String path : paths) out.writeUTF(path);
                out.writeInt(samples.size());
                for (var entry : samples.entrySet()) {
                    out.writeUTF(entry.getKey());
                    out.writeInt(entry.getValue().count);
                    out.writeUTF(entry.getValue().id);
                }
            }
            synchronized (CacheCleanup.class) {
                if (!stopped.getAsBoolean() && queue(g).contains(ThumbnailStore.hash(key)))
                    CacheCleanup.publish(ticket, temp, target);
            }
        } catch (IOException ignored) {
            // 存储空间不足时保留上一份队列，生成过程仍可继续。
        } finally {
            CacheParts.finish(temp);
        }
    }
}
