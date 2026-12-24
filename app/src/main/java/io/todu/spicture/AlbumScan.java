package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.Context;
import android.content.Intent;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.provider.MediaStore;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 将本机相册的相对路径映射到实际存储卷，只通知系统扫描对应目录。 */
final class AlbumScan {
    static final int PICK_DIRECTORY = 84;

    static void pick(Gallery gallery) {
        try {
            var intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            gallery.startActivityForResult(intent, PICK_DIRECTORY);
        } catch (RuntimeException unavailable) {
            gallery.toast(tr(R.string.ui_picker_unavailable));
        }
    }

    static void selected(Gallery gallery, Uri tree, Runnable reload) {
        scan(gallery, () -> selectedDirectory(gallery.getApplicationContext(), tree), reload, true);
    }

    // 系统媒体扫描器只接受本机路径。限定存储卷，避免扫描其他存储卡上的同名目录。
    private static String[] selectedDirectory(Context context, Uri tree) {
        if (!"com.android.externalstorage.documents".equals(tree.getAuthority())
                || !DocumentsContract.isTreeUri(tree)) return new String[0];
        String id = DocumentsContract.getTreeDocumentId(tree);
        int split = id.indexOf(':');
        if (split <= 0) return new String[0];
        String volume = id.substring(0, split);
        String name = "primary".equalsIgnoreCase(volume) ? MediaStore.VOLUME_EXTERNAL_PRIMARY
                : volume.toLowerCase(java.util.Locale.ROOT);
        return directories(context, id.substring(split + 1), Set.of(name));
    }

    static void request(Gallery gallery, String album, List<Media> items, Runnable reload) {
        scan(gallery, () -> {
            Set<String> volumes = new HashSet<>();
            for (Media item : items)
                if (item.uri != null && item.remote == null) volumes.add(MediaStore.getVolumeName(item.uri));
            return directories(gallery.getApplicationContext(), album, volumes);
        }, reload, false);
    }

    private static void scan(Gallery gallery, Supplier<String[]> directories, Runnable reload, boolean manual) {
        Context context = gallery.getApplicationContext();
        var main = new Handler(Looper.getMainLooper());
        // 部分设备不回调目录扫描结果，超时后仍可读取已有的系统索引。
        Runnable finish = new Runnable() {
            boolean done;
            public void run() {
                if (done) return;
                done = true;
                main.removeCallbacks(this);
                reload.run();
            }
        };

        gallery.io.execute(() -> {
            try {
                String[] paths = directories.get();
                if (paths.length > 0) {
                    var remaining = new AtomicInteger(paths.length);
                    MediaScannerConnection.scanFile(context, paths, null, (path, uri) -> {
                        if (remaining.decrementAndGet() == 0) main.post(finish);
                    });
                    main.postDelayed(finish, 8000);
                    if (manual) main.post(() -> {
                        if (!gallery.isDestroyed()) gallery.toast(tr(R.string.ui_requested_a_media_scan));
                    });
                    return;
                }
            } catch (RuntimeException unavailable) {
                // 存储卡卸载或系统拒绝扫描时仍刷新媒体库。
            }
            if (manual) main.post(() -> {
                if (!gallery.isDestroyed()) gallery.toast(tr(R.string.ui_select_a_local_folder_to_scan));
            });
            else main.post(finish);
        });
    }

    private static String[] directories(Context context, String album, Set<String> volumes) {
        if (album.startsWith("/") || album.contains("../") || album.isBlank()) return new String[0];
        Set<String> paths = new HashSet<>();
        for (var volume : context.getSystemService(StorageManager.class).getStorageVolumes()) {
            File root = volume.getDirectory();
            if (root == null || volume.getMediaStoreVolumeName() == null || !volumes.isEmpty() && !volumes.contains(volume.getMediaStoreVolumeName())) continue;
            File directory = new File(root, album);
            if (directory.toPath().normalize().startsWith(root.toPath())
                    && !directory.toPath().normalize().equals(root.toPath()))
                paths.add(directory.getAbsolutePath());
        }
        return paths.toArray(new String[0]);
    }
}
