package io.todu.spicture;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.os.storage.StorageManager;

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
        // 文件已完整写入，扫描超时也保留成品，后续媒体通知可继续登记。
        var indexed = new CompletableFuture<Uri>();
        MediaScannerConnection.scanFile(context, new String[]{file.toString()}, new String[]{item.mime},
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
