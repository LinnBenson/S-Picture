package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.*;

import java.io.*;

/** 点击实况按钮循环播放，长按临时播放。静态图始终保留在下层。 */
final class Motion implements TextureView.SurfaceTextureListener {
    private final Viewer viewer;
    private final Media media;
    private final TextureView texture;
    private MediaPlayer player;
    final boolean looping;

    static boolean needsDetection(Media m) {
        return m.motion == 0 && m.uri != null && switch (m.mime) {
            case "image/jpeg", "image/heic", "image/heif" -> true;
            default -> false;
        };
    }

    static void detect(Gallery c, Media m) {
        detect(c, m, m.remote == null ? c.livePairs : null);
    }

    static void detect(Gallery c, Media m, LivePairs pairs) {
        try (InputStream input = c.getContentResolver().openInputStream(m.uri)) {
            if (input instanceof FileInputStream file) {
                try {
                    var clip = SamsungMotion.find(file.getChannel(), m.size);
                    if (clip != null) {
                        m.samsungOffset = clip.offset();
                        m.motion = clip.length();
                        return;
                    }
                } catch (IOException ignored) {
                    // 部分内容提供方只支持顺序读取，继续尝试 XMP。
                }
            }
            byte[] head = MotionRange.header();
            int count = MotionRange.readHeader(input, head);
            long length = MotionRange.parse(input, m.size, head, count);
            if (length <= 0 && pairs != null) pairs.detect(c, m, head, count);
            m.motion = length;
        } catch (Exception ignored) {
            m.motion = -1;
        }
    }

    Motion(Viewer viewer, boolean looping) {
        this.looping = looping;
        this.viewer = viewer;
        media = viewer.m;
        texture = new TextureView(viewer.g);
        texture.setOpaque(false);

        texture.setSurfaceTextureListener(this);
    }

    void start() {
        viewer.mediaLayer.addView(
                texture,
                new android.widget.FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        if (viewer.motion != this) return;
        MediaPlayer p = player = new MediaPlayer();
        Surface output = new Surface(surface);
        try {
            p.setSurface(output);
            Media paired = media.pairedVideo;
            if (paired != null && paired.remote != null) {
                var server = viewer.g.net.server;
                if (server == null) throw new IOException();
                p.setDataSource(server.source(paired.remote, paired.size, () -> player != p));
            } else {
                var uri = paired == null ? media.uri : paired.uri;
                try (var fd = viewer.g.getContentResolver().openFileDescriptor(uri, "r")) {
                    if (fd == null) throw new IOException();
                    if (paired != null) p.setDataSource(fd.getFileDescriptor());
                    else {
                        long offset = media.samsungOffset >= 0 ? media.samsungOffset : media.size - media.motion;
                        p.setDataSource(fd.getFileDescriptor(), offset, media.motion);
                    }
                }
            }
            p.setOnPreparedListener(
                    ready -> {
                        if (player != ready) return;
                        fit();
                        ready.setLooping(looping);
                        ready.start();
                    });
            p.setOnCompletionListener(
                    source -> {
                        if (source == player) viewer.endLive();
                    });
            p.setOnErrorListener(
                    (source, what, extra) -> {
                        if (source == player) failed();
                        return true;
                    });
            p.prepareAsync();
        } catch (Exception e) {
            failed();
        } finally {
            output.release();
        }
    }

    private void fit() {
        int w = texture.getWidth(), h = texture.getHeight();
        if (player == null
                || w == 0
                || h == 0
                || player.getVideoWidth() == 0
                || player.getVideoHeight() == 0) return;
        float ratio = (float) player.getVideoWidth() / player.getVideoHeight();
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        matrix.setScale(Math.min(1f, h * ratio / w), Math.min(1f, w / ratio / h), w / 2f, h / 2f);
        texture.setTransform(matrix);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int w, int h) {
        fit();
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {}

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        if (player != null) {
            player.release();
            player = null;
        }
        return true;
    }

    private void failed() {
        viewer.endLive();
        viewer.g.toast(tr(R.string.ui_cannot_play_motion_photo));
    }

    void release() {
        if (player != null) {
            player.release();
            player = null;
        }
        viewer.mediaLayer.removeView(texture);
    }
}
