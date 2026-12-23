package io.todu.spicture;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;

/** 编辑和加密恢复的工作目录。任务可能长时间等待授权，不能仅按时间判断是否仍在使用。 */
final class WorkDirectories {
    static final String EDIT = "photo-edit-", RESTORE = "vault-in-";
    private static final Set<File> active = new HashSet<>();
    private static final Set<String> INTERMEDIATE = Set.of("clip.mp4", "edited.mp4", "still.jpg",
            "result.png", "result.jpg", "result.webp", "result.heic");

    static synchronized File create(Context context, String prefix) throws IOException {
        File dir = Files.createTempDirectory(context.getNoBackupFilesDir().toPath(), prefix).toFile();
        active.add(dir);
        return dir;
    }

    static synchronized void beginImport(File dir) throws IOException {
        if (!dir.mkdirs()) throw new IOException();
        active.add(dir);
    }

    // 复用相册已有的目录遍历，只处理没有正式内容的导入目录，不另扫整个相册。
    static void abandonedImport(File dir, long cutoff) {
        synchronized (WorkDirectories.class) {
            if (active.contains(dir)) return;
        }
        if (!VaultStore.validId(dir.getName()) || Files.isSymbolicLink(dir.toPath())
                || dir.lastModified() >= cutoff) return;
        // 无法读取属性时保留元数据，只有确认没有成品才能清理。
        if (!Files.notExists(dir.toPath().resolve("content"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        File pending = new File(dir, "pending");
        if (pending.exists() && (pending.lastModified() >= cutoff || !pending.delete())) return;
        new File(dir, "info").delete();
        dir.delete();
    }

    static synchronized void finish(File dir) {
        active.remove(dir);
    }

    // 同步开始时仅回收上轮恢复残留，常规清理还会检查过期的编辑中间文件。
    static void prune(Context context, long cutoff, boolean includeEdits) {
        File[] dirs = context.getNoBackupFilesDir().listFiles();
        if (dirs == null) return;
        for (File dir : dirs) {
            boolean restore = dir.getName().startsWith(RESTORE);
            if (!restore && !(includeEdits && dir.getName().startsWith(EDIT))) continue;
            synchronized (WorkDirectories.class) {
                if (active.contains(dir)) continue;
            }
            if (Files.isSymbolicLink(dir.toPath()) || !dir.isDirectory() || dir.lastModified() >= cutoff) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File file : files) {
                String name = file.getName();
                // 写回失败时 original 可能是唯一可恢复的原件，未知文件也一律保留。
                boolean disposable = restore
                        ? name.equals("content") || name.equals("info")
                                || name.startsWith("info-") && name.endsWith(".tmp")
                        : INTERMEDIATE.contains(name) || name.startsWith("input.");
                if (disposable && file.isFile() && file.lastModified() < cutoff) file.delete();
            }
            dir.delete();
        }
    }
}
