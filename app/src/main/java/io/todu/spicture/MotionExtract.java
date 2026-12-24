package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.provider.MediaStore;
import java.io.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 直接将实况片段写到原片所在的存储卷或服务器目录，不生成中间文件。 */
final class MotionExtract {
    private static final AtomicBoolean busy = new AtomicBoolean();

    static void start(Gallery g, Media item) {
        if (!item.live() || item.uri == null || item.trash || item.vault != null) return;
        if (!busy.compareAndSet(false, true)) {
            g.toast(tr(R.string.ui_extracting_motion_video));
            return;
        }
        Server server = item.remote == null ? null : g.net.server;
        String root = g.net.path;
        g.io.execute(() -> {
            String notice;
            try {
                save(g, item, server, root);
                notice = tr(R.string.ui_video_saved_to_the_original_folder);
            } catch (Exception failure) {
                notice = tr(R.string.ui_extraction_failed_check_the_original_and);
            } finally {
                busy.set(false);
            }
            String message = notice;
            g.runOnUiThread(() -> {
                if (!g.isDestroyed()) g.toast(message);
            });
        });
    }

    private static void save(Gallery g, Media item, Server server, String root) throws Exception {
        int dot = item.name.lastIndexOf('.');
        Media paired = item.pairedVideo;
        String name = (dot > 0 ? item.name.substring(0, dot) : item.name)
                + tr(R.string.ui_motion_suffix) + (paired == null ? ".mp4" : ".mov");
        var video = new Media(null, name, item.path, paired == null ? "video/mp4" : "video/quicktime",
                item.time, paired == null ? item.motion : paired.size, 0, 0, false, false);
        if (paired != null) {
            // 保存前重新核对实际读取的视频，避免目录刷新前复制了被替换的同名文件。
            String id = LivePairs.photoId(g, item);
            if (id == null || paired.removed) throw new IOException();
            if (paired.remote != null) {
                if (server == null) throw new IOException();
                server.checkPath(paired, root);
                try (var remote = server.source(paired.remote, paired.size, g::isDestroyed)) {
                    if (!id.equalsIgnoreCase(LivePairId.movie(remote::readAt, paired.size)))
                        throw new IOException();
                    write(g, item, video, remote.input(), server, root);
                }
                return;
            }
            try (var input = g.getContentResolver().openInputStream(paired.uri)) {
                if (!(input instanceof FileInputStream file)
                        || !id.equalsIgnoreCase(LivePairs.localId(file, paired.size))) throw new IOException();
                write(g, item, video, file, server, root);
            }
            return;
        }
        try (var source = g.getContentResolver().openInputStream(item.uri)) {
            if (!(source instanceof FileInputStream file)) throw new IOException();
            var clip = new MotionClipInput(file, item.size, video.size, item.samsungOffset);
            write(g, item, video, clip, server, root);
        }
    }

    private static void write(Gallery g, Media item, Media video, InputStream input,
            Server server, String root) throws Exception {
        var bytes = new TransferBytes(video.size, false, g::isDestroyed);
        if (item.remote == null) {
            String volume = MediaStore.getVolumeName(item.uri);
            new Actions(g, video).copy(item.path, input, bytes, false, volume);
        } else {
            if (server == null || item.removed) throw new IOException();
            synchronized (server) {
                server.checkPath(item, root);
                server.uploader(item.path).put(video, input, false, bytes, item.time);
            }
        }
    }
}
