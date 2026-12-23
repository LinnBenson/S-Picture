package io.todu.spicture;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.provider.MediaStore;

import java.io.*;
import java.nio.file.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 常规目录使用媒体库的待发布机制。其他目录只向已关联的本机位置写入新文件。 */
final class MediaDestination {
    static boolean mediaFolder(String path, boolean photos, boolean videos) {
        return path.startsWith("DCIM/") || (!videos && path.startsWith("Pictures/"))
                || (!photos && path.startsWith("Movies/"));
    }

    static boolean downloads(String path) {
        return path.startsWith(Environment.DIRECTORY_DOWNLOADS + "/");
    }

    static boolean needsAccess(String path) {
        return !downloads(path) && !mediaFolder(path, false, false)
                && !Environment.isExternalStorageManager();
    }

    static Uri save(Context context, Media item, String album, String volume, InputStream input,
            TransferBytes bytes, boolean exactName) throws Exception {
        if (mediaFolder(album, false, false) || downloads(album)) {
            try {
                return Actions.copy(context.getContentResolver(), item, album, input, bytes, false, volume);
            } catch (IllegalArgumentException rejected) {
                // 媒体库拒绝插入时尚未读取网络流，例如部分设备不允许在图片目录中创建视频。
                if (!Environment.isExternalStorageManager()) throw rejected;
            }
        }
        if (!Environment.isExternalStorageManager()) throw new SecurityException();
        Path dir = directory(context, volume, album);
        if (item.name.isEmpty() || item.name.startsWith(".") || item.name.contains("/")
                || item.name.contains("\\")) throw new IOException("文件名无效");
        Path file;
        // 独占创建，避免覆盖尚未被媒体库收录的本机文件。
        for (int suffix = 0; ; suffix++) {
            bytes.check();
            file = dir.resolve(ServerUpload.candidate(item.name, suffix));
            OutputStream output;
            try {
                output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException conflict) {
                if (exactName || suffix >= 9999) throw conflict;
                continue;
            }
            try (output) {
                bytes.copy(input, output);
                bytes.check();
            } catch (IOException | RuntimeException failure) {
                Files.deleteIfExists(file);
                throw failure;
            }
            break;
        }
        if (Files.size(file) != item.size) {
            Files.deleteIfExists(file);
            throw new IOException("写入大小不符");
        }
        return scan(context, file, item.mime);
    }

    // 只在原件所在目录发布。网络中断、空间不足或系统拒绝原子替换时，不能截断原件。
    static Uri replace(Context context, Media remote, Media local, String album, InputStream input,
            TransferBytes bytes) throws Exception {
        String volume = MediaStore.getVolumeName(local.uri);
        Path dir = directory(context, volume, album);
        Path file = dir.resolve(local.name);
        if (!dir.equals(file.getParent()) || !local.name.equals(remote.name)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException();
        var before = android.system.Os.stat(file.toString());
        if (before.st_size != local.size || local.fileModified > 0 && before.st_mtime != local.fileModified)
            throw new IOException("本机文件已变化");
        Path temp = Files.createTempFile(dir, ".spicture-", ".tmp");
        try {
            try (var out = new FileOutputStream(temp.toFile())) {
                bytes.copy(input, out);
                out.getFD().sync();
            }
            if (Files.size(temp) != remote.size) throw new IOException("写入大小不符");
            // 即使文件名没变，下载期间原件也可能已被编辑或换成另一份文件。
            checkOriginal(context, local, album);
            var now = android.system.Os.stat(file.toString());
            if (before.st_ino != now.st_ino || before.st_size != now.st_size
                    || !before.st_mtim.equals(now.st_mtim) || !before.st_ctim.equals(now.st_ctim))
                throw new IOException("本机文件已变化");
            bytes.check();
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        return scan(context, file, remote.mime);
    }

    // 同名新文件可能恰好与旧文件等大且在同一秒内写入，发布前再核对媒体库身份。
    private static void checkOriginal(Context context, Media local, String album) throws IOException {
        try (var row = context.getContentResolver().query(local.uri,
                new String[]{"_display_name", "relative_path", "generation_modified", "is_pending", "is_trashed"},
                null, null, null)) {
            if (row == null || !row.moveToFirst() || !local.name.equals(row.getString(0))
                    || !album.equals(row.getString(1)) || local.modified != row.getLong(2)
                    || row.getInt(3) != 0 || row.getInt(4) != 0) throw new IOException("本机文件已变化");
        }
    }

    private static Uri scan(Context context, Path file, String mime) throws Exception {
        // 文件已完整写入，扫描超时也保留成品，后续媒体通知可继续登记。
        var indexed = new CompletableFuture<Uri>();
        MediaScannerConnection.scanFile(context, new String[]{file.toString()}, new String[]{mime},
                (path, uri) -> indexed.complete(uri));
        Uri result = indexed.get(10, TimeUnit.SECONDS);
        if (result == null) throw new IOException("媒体库未收录");
        return result;
    }

    private static Path directory(Context context, String volume, String album) throws IOException {
        if (album.regionMatches(true, 0, "Android/", 0, 8)
                && !album.regionMatches(true, 0, "Android/media/", 0, 14))
            throw new IOException("目录不可用");
        for (var disk : context.getSystemService(StorageManager.class).getStorageVolumes()) {
            if (!volume.equals(disk.getMediaStoreVolumeName()) || disk.getDirectory() == null) continue;
            Path root = disk.getDirectory().toPath().toRealPath();
            Path dir = root;
            for (String part : album.split("/")) {
                if (part.isEmpty() || part.startsWith(".") || part.contains("\\")
                        || dir.equals(root) && album.equalsIgnoreCase("Android"))
                    throw new IOException("目录不可用");
                dir = dir.resolve(part);
                if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.createDirectory(dir);
                    } catch (FileAlreadyExistsException concurrent) {
                        // 同批文件可能同时恢复到刚被清空的相册。
                    }
                }
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !dir.toRealPath().equals(dir))
                    throw new IOException("目录不可用");
            }
            if (!dir.equals(root)) return dir;
        }
        throw new IOException("原存储不可用");
    }
}
