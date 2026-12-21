package io.todu.spicture;

import android.app.Activity;
import android.net.Uri;
import android.provider.MediaStore;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.effect.Crop;
import androidx.media3.transformer.*;

import java.util.List;

/** 原片替换和权限请求在主线程调度，文件处理在后台执行。 */
final class PhotoReplacement implements Transformer.Listener {
    static final int REQUEST = 72;
    private final Gallery g;
    private final Media item;
    private final PhotoTransform edit;
    private final PhotoEditor editor;
    private final boolean staticOnly;
    private final NetworkPhotoReplace network;
    private volatile boolean cancelled;
    private boolean working, waiting;
    private String stage = "创建原片备份失败";
    private ReplacementFiles files;
    private Transformer transformer;

    PhotoReplacement(Gallery g, Media item, PhotoTransform transform, PhotoEditor editor, boolean staticOnly) {
        this.staticOnly = staticOnly;
        network = item.remote == null ? null : new NetworkPhotoReplace(g, item);
        this.g = g;
        this.item = item;
        this.editor = editor;
        edit = new PhotoTransform(transform);
    }

    void start() {
        boolean live = !staticOnly && item.motion > 0;
        background(() -> {
            files = new ReplacementFiles(g, item, staticOnly);
            files.prepare(() -> cancelled);
            if (!live) files.assemble(g, edit, () -> cancelled);
        }, live ? this::transcode : this::request);
    }

    private void transcode() {
        stage = "实况视频转码启动失败";
        var c = edit.crop;
        // Media3 使用中心原点，纵轴向上；裁切框使用左上角原点。
        var crop = new Crop(2*c.left-1, 2*c.right-1, 1-2*c.bottom, 1-2*c.top);
        var input = new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(files.video)))
                .setEffects(new Effects(List.of(), List.of(crop))).build();
        transformer = new Transformer.Builder(g).setVideoMimeType(MimeTypes.VIDEO_H264)
                .addListener(this).build();
        transformer.start(input, files.cropped.getPath());
    }

    @Override
    public void onCompleted(Composition composition, ExportResult result) {
        transformer = null;
        if (!cancelled) background(() -> files.assemble(g, edit, () -> cancelled), this::request);
    }

    @Override
    public void onError(Composition composition, ExportResult result, ExportException error) {
        transformer = null;
        if (!cancelled) fail("实况视频转码失败（" + error.errorCode + "）");
    }

    private void request() {
        if (network != null) {
            if (!staticOnly || !network.current()) {
                fail("网络相册已变化");
                return;
            }
            background(() -> network.write(files, () -> cancelled), () -> {
                network.publish();
                clear();
                editor.replaced();
            });
            return;
        }
        stage = "无法请求系统修改权限";
        try {
            var write = MediaStore.createWriteRequest(g.getContentResolver(), List.of(item.uri));
            waiting = true;
            g.startIntentSenderForResult(write.getIntentSender(), REQUEST, null, 0, 0, 0);
        } catch (Exception error) {
            fail(stage);
        }
    }

    void permission(int result) {
        if (cancelled || !waiting) return;
        waiting = false;
        if (result != Activity.RESULT_OK) {
            cancel();
            editor.failed("已取消保存");
            return;
        }
        background(files::replace, () -> {
            clear();
            editor.replaced();
        });
    }

    private interface Work {
        void run() throws Exception;
    }

    private void background(Work task, Runnable next) {
        working = true;
        g.io.execute(() -> {
            String reason = null;
            try {
                task.run();
            } catch (PhotoMetadata.Mismatch mismatch) {
                reason = "拍摄信息不一致（" + mismatch.tag + "）";
            } catch (EditedPhoto.ImageTooLarge e) {
                reason = "原图尺寸超出单张位图限制";
            } catch (OutOfMemoryError e) {
                reason = "保存时内存不足";
            } catch (Exception e) {
                reason = files == null ? stage : files.failure;
                if (e instanceof SecurityException) reason = "没有原片读写权限";
            }
            String failure = reason;
            g.runOnUiThread(() -> {
                working = false;
                if (cancelled) {
                    clear();
                    return;
                }
                if (failure != null) {
                    fail(failure);
                    return;
                }
                try {
                    next.run();
                } catch (RuntimeException e) {
                    fail(stage);
                }
            });
        });
    }

    private void fail(String reason) {
        boolean recovery = files != null && files.needsRecovery();
        boolean unverified = files != null && files.originalUnverified;
        cancel();
        if (network != null && network.warning() != null) editor.failed(network.warning());
        else if (recovery) editor.failed("未能恢复原片，已保留应用内备份");
        else if (unverified) editor.failed("原片已变化或无法读取，请重新打开照片");
        else editor.replacementFailed(reason + "，原片已保留");
    }

    void cancel() {
        cancelled = true;
        if (transformer != null) transformer.cancel();
        transformer = null;
        if (!working) clear();
    }

    private void clear() {
        if (files != null) files.clear();
        files = null;
    }
}
