package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.provider.MediaStore;

import java.io.*;
import android.provider.DocumentsContract;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 常规目录使用媒体库的待发布机制。其他目录只向已关联的本机位置写入新文件。 */
final class MediaDestination {
    private static final String FOLDER = "S Picture";
    static final String BASE = "Pictures/" + FOLDER + "/";

    // 目录选择器需要已有目录。部分设备拒绝直接创建时，仍可由用户在选择器里新建。
    static void ensureFolder(String album) {
        File root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
        File folder = new File(new File(root, FOLDER), album);
        try {
            if (!folder.isDirectory()) folder.mkdirs();
        } catch (SecurityException denied) {
            // 分区存储限制下由系统选择器或媒体库创建。
        }
    }

    static boolean mediaFolder(String path, boolean photos, boolean videos) {
        return path.startsWith("DCIM/") || (!videos && path.startsWith("Pictures/"))
                || (!photos && path.startsWith("Movies/"));
    }

    static boolean downloads(String path) {
        return path.startsWith(Environment.DIRECTORY_DOWNLOADS + "/");
    }

    static boolean custom(String path) {
        return !downloads(path) && !mediaFolder(path, false, false);
    }

    static Uri save(Context context, Media item, String album, String volume, InputStream input,
            TransferBytes bytes, Uri folder) throws Exception {
        if (!custom(album)) {
            try {
                return Actions.copy(context.getContentResolver(), item, album, input, bytes, false, volume);
            } catch (IllegalArgumentException rejected) {
                // 媒体库拒绝插入时尚未消费输入流，允许使用已授权的目录。
                if (folder == null) throw new SecurityException(tr(R.string.ui_folder_access_required), rejected);
            }
        }
        if (folder == null) throw new SecurityException(tr(R.string.ui_folder_access_required));
        return publish(context, item, album, volume, input, bytes, folder);
    }

    // 使用提供方独占创建的临时文档，传输成功后才发布原名，绝不接受自动编号的重名文件。
    private static Uri publish(Context context, Media item, String album, String volume,
            InputStream input, TransferBytes bytes, Uri folder) throws Exception {
        var resolver = context.getContentResolver();
        if (item.name.startsWith(".")) throw new IOException("文件名无效");
        Uri expected = AlbumAccess.child(folder, item.name);
        Uri temp = DocumentsContract.createDocument(resolver, folder, "application/octet-stream",
                ".spicture-" + java.util.UUID.randomUUID() + ".tmp");
        if (temp == null) throw new IOException("无法创建文件");
        try {
            try (var output = resolver.openOutputStream(temp, "w")) {
                bytes.copy(input, output);
            }
            bytes.check();
            DocumentFolder.checkSize(resolver, temp, item.size);
            Uri result = DocumentsContract.renameDocument(resolver, temp, item.name);
            if (result == null) throw new IOException("文件改名失败");
            temp = result;
            if (!expected.equals(result)) throw new java.nio.file.FileAlreadyExistsException(item.name);
            temp = null;
        } finally {
            if (temp != null) DocumentsContract.deleteDocument(resolver, temp);
        }
        try {
            Uri media = MediaStore.getMediaUri(context, expected);
            if (media != null) return media;
        } catch (IllegalArgumentException unavailable) {
            // 部分设备在改名后尚未登记新文档。
        }
        return scan(context, volume, album, item);
    }

    // 同名新文件可能恰好与旧文件等大且在同一秒内写入，发布前再核对媒体库身份。
    static void checkOriginal(Context context, Media local, String album) throws IOException {
        try (var row = context.getContentResolver().query(local.uri,
                new String[]{"_display_name", "relative_path", "generation_modified", "is_pending", "is_trashed"},
                null, null, null)) {
            if (row == null || !row.moveToFirst() || !local.name.equals(row.getString(0))
                    || !album.equals(row.getString(1)) || local.modified != row.getLong(2)
                    || row.getInt(3) != 0 || row.getInt(4) != 0) throw new IOException("本机文件已变化");
        }
    }

    // 只通知媒体库更新，不通过存储路径打开文件。
    static Uri scan(Context context, String volume, String album, Media item) throws Exception {
        File root = null;
        for (var disk : context.getSystemService(StorageManager.class).getStorageVolumes())
            if (volume.equals(disk.getMediaStoreVolumeName())) root = disk.getDirectory();
        if (root == null) throw new IOException("原存储不可用");
        File file = new File(new File(root, album), item.name);
        var indexed = new CompletableFuture<Uri>();
        MediaScannerConnection.scanFile(context, new String[]{file.toString()}, new String[]{item.mime},
                (path, uri) -> indexed.complete(uri));
        Uri result = indexed.get(10, TimeUnit.SECONDS);
        if (result == null) throw new IOException("媒体库未收录");
        return result;
    }
}
