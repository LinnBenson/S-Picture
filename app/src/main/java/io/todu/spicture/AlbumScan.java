package io.todu.spicture;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.provider.MediaStore;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** 将本机相册的相对路径映射到实际存储卷，只通知系统扫描对应目录。 */
final class AlbumScan {
    static void request(Gallery gallery, String album, List<Media> items, Runnable reload) {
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
        main.postDelayed(finish, 8000);
        gallery.io.execute(() -> {
            try {
                String[] paths = directories(context, album, items);
                if (paths.length > 0) {
                    var remaining = new AtomicInteger(paths.length);
                    MediaScannerConnection.scanFile(context, paths, null, (path, uri) -> {
                        if (remaining.decrementAndGet() == 0) main.post(finish);
                    });
                    return;
                }
            } catch (RuntimeException unavailable) {
                // 存储卡卸载或系统拒绝扫描时仍刷新媒体库。
            }
            main.post(finish);
        });
    }

    private static String[] directories(Context context, String album, List<Media> items) {
        if (album.startsWith("/") || album.contains("../") || album.isBlank()) return new String[0];
        Set<String> volumes = new HashSet<>();
        for (Media item : items)
            if (item.uri != null && item.remote == null) volumes.add(MediaStore.getVolumeName(item.uri));
        Set<String> paths = new HashSet<>();
        for (var volume : context.getSystemService(StorageManager.class).getStorageVolumes()) {
            File root = volume.getDirectory();
            if (root == null || !volumes.isEmpty() && !volumes.contains(volume.getMediaStoreVolumeName())) continue;
            File directory = new File(root, album);
            if (directory.toPath().normalize().startsWith(root.toPath())
                    && !directory.toPath().normalize().equals(root.toPath()))
                paths.add(directory.getAbsolutePath());
        }
        return paths.toArray(new String[0]);
    }
}
