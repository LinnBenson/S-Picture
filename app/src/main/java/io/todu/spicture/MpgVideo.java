package io.todu.spicture;

import android.os.ParcelFileDescriptor;
import android.view.TextureView;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.MediaPlayer;

import java.io.IOException;
import java.util.ArrayList;

/** MPEG 和其他播放器无法解码的视频共用 VLC，保留详情页的手势和控件。 */
final class MpgVideo extends TextureView implements VideoControl {
    private final Viewer viewer;
    private final Media item;
    private volatile boolean released, background;
    private final ReadCancellation read = new ReadCancellation(() -> released);
    private LibVLC engine;
    private MediaPlayer player;
    private ParcelFileDescriptor input;
    private boolean ready, playing, ended;
    private volatile MpgInput remoteInput;
    private int volume;
    private float ratio;
    private Runnable seekDone;

    MpgVideo(Viewer viewer) {
        super(viewer.g);
        this.viewer = viewer;
        read.startup = viewer.startup;
        item = viewer.m;
        setOpaque(false);
    }

    void prepare() {
        var g = viewer.g;
        Server server = viewer.videoServer;
        VideoRanges ranges = viewer.videoRanges;
        g.io.execute(() -> {
            try {
                if (released) return;
                var file = MpgInput.open(g, server, item, ranges, read, this::bufferChanged,
                        value -> {
                            remoteInput = value;
                            if (background) value.background(true);
                        });
                try {
                    if (released) {
                        file.close();
                        return;
                    }
                    var options = new ArrayList<String>();
                    options.add("--no-video-title-show");
                    options.add("--no-sub-autodetect-file");
                    var vlc = new LibVLC(g.getApplicationContext(), options);
                    g.runOnUiThread(() -> attach(vlc, file));
                } catch (RuntimeException | LinkageError error) {
                    file.close();
                    throw error;
                }
            } catch (IOException | RuntimeException | LinkageError error) {
                g.runOnUiThread(this::failed);
            }
        });
    }

    private void attach(LibVLC vlc, ParcelFileDescriptor file) {
        if (released) {
            RELEASES.execute(() -> dispose(null, vlc, file));
            return;
        }
        engine = vlc;
        input = file;
        try {
            player = new MediaPlayer(engine);
            var output = player.getVLCVout();
            output.setVideoView(this);
            if (getWidth() > 0 && getHeight() > 0) output.setWindowSize(getWidth(), getHeight());
            output.attachViews((vout, w, h, visibleW, visibleH, num, den) -> {
                if (released || visibleW <= 0 || visibleH <= 0) return;
                ratio = (float) visibleW / visibleH;
                if (num > 0 && den > 0) ratio *= (float) num / den;
                if (viewer.video == this) viewer.floating.updateAspect(ratio);
                requestLayout();
            });
            viewer.watchTexture(this);
            var source = new org.videolan.libvlc.Media(engine, input.getFileDescriptor());
            try {
                source.setHWDecoderEnabled(false, false);
                source.addOption(":no-spu");
                player.setMedia(source);
            } finally {
                source.release();
            }
            player.setEventListener(this::event);
            // 首帧出现前静音，等详情页按自动播放设置接管。
            player.setVolume(0);
            player.play();
        } catch (RuntimeException | LinkageError error) {
            failed();
        }
    }

    private void event(MediaPlayer.Event event) {
        if (released || viewer.video != this) return;
        switch (event.type) {
            case MediaPlayer.Event.Vout -> {
                if (event.getVoutCount() > 0 && !ready) {
                    ready = true;
                    viewer.prepared(this, this);
                    if (!playing) player.pause();
                    viewer.videoLoading(false);
                }
            }
            case MediaPlayer.Event.LengthChanged -> {
                if (event.getLengthChanged() > 0) {
                    item.duration = event.getLengthChanged();
                    if (ready && viewer.playback != null) viewer.playback.refreshDuration();
                }
            }
            case MediaPlayer.Event.Buffering -> {
                if (ready && event.getBuffering() >= 100) viewer.videoLoading(false);
                else if (playing) viewer.waitForVideo();
            }
            case MediaPlayer.Event.Playing -> player.setVolume(ready ? volume : 0);
            case MediaPlayer.Event.EndReached -> {
                if (!ready) {
                    failed();
                    return;
                }
                ended = true;
                playing = false;
                if (viewer.playback != null) viewer.playback.complete();
            }
            case MediaPlayer.Event.EncounteredError -> failed();
        }
    }

    private void failed() {
        if (!released && viewer.video == this) viewer.movieError(this);
    }

    @Override
    protected void onMeasure(int w, int h) {
        if (ratio <= 0) {
            super.onMeasure(w, h);
            return;
        }
        int width = Math.min(MeasureSpec.getSize(w), Math.round(MeasureSpec.getSize(h) * ratio));
        setMeasuredDimension(width, Math.round(width / ratio));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (!released && player != null && w > 0 && h > 0) player.getVLCVout().setWindowSize(w, h);
    }

    public float displayAspect() { return ratio; }

    @Override
    public int getDuration() {
        long length = player.getLength();
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0, length > 0 ? length : item.duration));
    }

    private void bufferChanged() {
        viewer.g.runOnUiThread(() -> {
            if (!released && viewer.video == this && viewer.playback != null)
                viewer.playback.updateBuffer();
        });
    }

    int bufferedPosition(int current) {
        var remote = remoteInput;
        if (remote == null) return 0;
        int duration = getDuration();
        return (int) Math.min(duration, (long) current + remote.bufferedMillis(duration));
    }

    public int getCurrentPosition() {
        return (int) Math.max(0, player.getTime());
    }

    public void volume(float value) {
        volume = Math.round(value * 100);
        player.setVolume(volume);
    }

    public void start() {
        playing = true;
        if (!player.isPlaying()) player.play();
    }

    public void pause() {
        playing = false;
        if (player.isPlaying()) player.pause();
    }

    public void onSeek(Runnable done) {
        seekDone = done;
    }

    public void seekTo(int target) {
        if (ended) {
            ended = false;
            player.stop();
            if (remoteInput != null) remoteInput.finished(false);
            try {
                android.system.Os.lseek(input.getFileDescriptor(), 0, android.system.OsConstants.SEEK_SET);
            } catch (android.system.ErrnoException error) {
                failed();
                return;
            }
        } else {
            var source = remoteInput;
            if (source != null) {
                source.seeking();
                viewer.g.net.previews.prioritizeSeek();
            }
            player.setTime(target);
        }
        post(() -> {
            if (!released && seekDone != null) seekDone.run();
        });
    }

    void finishReads() {
        var source = remoteInput;
        if (source != null) source.finished(true);
    }

    void background(boolean hidden) {
        background = hidden;
        var source = remoteInput;
        if (source != null) source.background(hidden);
    }

    void release() {
        if (released) return;
        released = true;
        read.abort();
        if (player != null) {
            player.setEventListener(null);
            player.getVLCVout().detachViews();
        }
        if (engine != null) {
            // 停止时可能仍有协议读取尚未返回，不在界面线程等待。
            var old = player;
            var vlc = engine;
            var file = input;
            player = null;
            engine = null;
            input = null;
            remoteInput = null;
            RELEASES.execute(() -> dispose(old, vlc, file));
        }
    }

    // 快速翻页时限制并行销毁数量，不占用网络请求的关闭线程。
    private static final java.util.concurrent.ThreadPoolExecutor RELEASES =
            new java.util.concurrent.ThreadPoolExecutor(2, 2, 10, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(), task -> new Thread(task, "MpgRelease"));
    static {
        RELEASES.allowCoreThreadTimeOut(true);
    }

    private static void dispose(MediaPlayer old, LibVLC vlc, ParcelFileDescriptor file) {
        try {
            if (old != null) {
                old.stop();
                old.release();
            }
        } finally {
            vlc.release();
            try {
                file.close();
            } catch (IOException ignored) {
            }
        }
    }
}
