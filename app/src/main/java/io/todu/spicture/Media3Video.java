package io.todu.spicture;

import android.view.TextureView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MediaSourceEventListener;

/** 视频由独立加载线程预读，播放器根据剩余缓冲决定何时继续读取。 */
final class Media3Video extends TextureView implements VideoControl, Player.Listener {
    static final String BUFFER_KEY = "networkBufferSeconds";
    static final int MIN_BUFFER = 5, MAX_BUFFER = 300;
    private final Viewer viewer;
    private final Media media;
    private final ExoPlayer player;
    private volatile boolean released;
    private final VideoDataSource.Reuse handles = new VideoDataSource.Reuse();
    private final ReadCancellation read = new ReadCancellation(() -> released);
    private boolean prepared, firstFrame, loadedToEnd;
    private float ratio;
    private Runnable seekDone;

    Media3Video(Viewer viewer) {
        super(viewer.g);
        this.viewer = viewer;
        read.startup = viewer.startup;
        media = viewer.m;
        setOpaque(false);
        Server server = viewer.videoServer;
        if (media.uri == null && server != null) {
            var blocks = viewer.videoRanges;
            handles.startup = server.startVideo(media, blocks);
            long gap = blocks.afterCached(0);
            if (gap < media.size && gap <= VideoRanges.BLOCK && (gap == 0 || handles.startup == null))
                handles.prime(server.source(media.remote, media.size, read).reuse(blocks), viewer.g.io);
        }
        // 首选解码器初始化失败时继续尝试设备提供的其他解码器。
        var renderers = new DefaultRenderersFactory(viewer.g).setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(viewer.g, renderers).setLoadControl(bufferControl()).build();
        player.addListener(this);
        player.setVideoTextureView(this);
    }

    private DefaultLoadControl bufferControl() {
        // 自动模式为一次快进预留余量，手动模式按所选时长控制预读上限。
        int skip = viewer.g.prefs.getInt(Playback.SKIP_KEY, Playback.DEFAULT_SKIP);
        int low = (Math.max(10, Math.min(skip, 60)) + 10) * 1000;
        int high = low + 15000;
        int seconds = media.remote == null ? 0 : viewer.g.prefs.getInt(BUFFER_KEY, 0);
        if (seconds >= MIN_BUFFER && seconds <= MAX_BUFFER) {
            high = seconds * 1000;
            low = high - Math.min(15000, high / 4);
        }
        // 限制高码率视频的内存占用，首播和卡顿后的恢复阈值不随预读时长增加。
        long budget = Runtime.getRuntime().maxMemory() / 6;
        int bytes = (int) Math.min(64L << 20, Math.max(8L << 20, budget));
        return new DefaultLoadControl.Builder()
                .setBackBuffer(media.remote == null ? 0 : 10000, true)
                .setBufferDurationsMs(low, high, media.remote == null ? 600 : 200, 2500)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setTargetBufferBytes(bytes)
                .build();
    }

    void prepare() {
        if (media.uri != null) {
            player.setMediaItem(MediaItem.fromUri(media.uri));
            player.prepare();
            return;
        }
        Server server = viewer.videoServer;
        if (server == null) {
            viewer.movieError(this);
            return;
        }
        var blocks = viewer.videoRanges;
        var factory = new ProgressiveMediaSource.Factory(
                () -> new VideoDataSource(server, media.remote, media.size, read, blocks, null).reuse(handles));
        // 地址只标识媒体类型，实际访问由当前会话完成。
        var uri = VideoDataSource.uri(media.name);
        var source = factory.createMediaSource(MediaItem.fromUri(uri));
        // 渐进式媒体加载完成才代表读到片尾，暂停预读或读到尾部索引都不算完成。
        source.addEventListener(new android.os.Handler(viewer.g.getMainLooper()),
                new MediaSourceEventListener() {
                    @Override
                    public void onLoadStarted(int window, MediaSource.MediaPeriodId period,
                            LoadEventInfo event, MediaLoadData data, int retryCount) {
                        setLoadedToEnd(false);
                    }

                    @Override
                    public void onLoadCompleted(int window, MediaSource.MediaPeriodId period,
                            LoadEventInfo event, MediaLoadData data) {
                        setLoadedToEnd(true);
                    }
                });
        player.setMediaSource(source);
        player.prepare();
    }

    private void setLoadedToEnd(boolean complete) {
        if (released || viewer.video != this) return;
        loadedToEnd = complete;
        if (viewer.videoBar != null) viewer.videoBar.updateBuffer();
    }

    @Override
    public void onTimelineChanged(androidx.media3.common.Timeline timeline, int reason) {
        if (!released && viewer.video == this && viewer.videoBar != null)
            viewer.videoBar.updateBuffer();
    }

    int bufferedPosition() {
        if (loadedToEnd || player.getPlaybackState() == Player.STATE_ENDED) return getDuration();
        return (int) Math.min(getDuration(), Math.max(0, player.getBufferedPosition()));
    }

    boolean buffering() {
        return player.getPlaybackState() == Player.STATE_BUFFERING;
    }

    boolean loading() {
        return player.isLoading();
    }

    @Override
    public void onIsLoadingChanged(boolean loading) {
        if (!released && viewer.video == this && viewer.videoBar != null)
            viewer.videoBar.updateBuffer();
    }

    @Override
    public void onPlaybackStateChanged(int state) {
        if (released || viewer.video != this) return;
        if (state == Player.STATE_BUFFERING) {
            viewer.waitForVideo();
        } else if (state == Player.STATE_READY) {
            handles.endStartup();
            viewer.videoLoading(false);
            if (!prepared) {
                // 不支持的视频轨道可能只留下声音，播放器仍会报告就绪。
                var tracks = player.getCurrentTracks();
                int video = androidx.media3.common.C.TRACK_TYPE_VIDEO;
                if (tracks.containsType(video) && !tracks.isTypeSelected(video)) {
                    viewer.movieError(this);
                    return;
                }
                prepared = true;
                media.duration = getDuration();
                viewer.prepared(this, this);
            }
        } else if (state == Player.STATE_ENDED && viewer.playback != null) {
            viewer.playback.complete();
        }
    }

    @Override
    public void onRenderedFirstFrame() {
        if (released || viewer.video != this) return;
        handles.endStartup();
        firstFrame = true;
        if (!buffering()) viewer.videoLoading(false);
    }

    @Override
    public void onPlayerError(PlaybackException error) {
        if (released) return;
        android.util.Log.w("SPicture.Video", error.getErrorCodeName());
        viewer.movieError(this);
    }

    @Override
    public void onVideoSizeChanged(VideoSize size) {
        if (size.width <= 0 || size.height <= 0) return;
        ratio = size.width * size.pixelWidthHeightRatio / size.height;
        if (viewer.video == this) viewer.floating.updateAspect(ratio);
        requestLayout();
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

    boolean hasFrame() { return firstFrame; }
    public float displayAspect() { return ratio; }

    @Override
    public int getDuration() {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0, player.getDuration()));
    }
    public int getCurrentPosition() { return (int) player.getCurrentPosition(); }
    public void start() { player.play(); }
    public void pause() { player.pause(); }
    public void volume(float value) { player.setVolume(value); }
    public void onSeek(Runnable done) { seekDone = done; }

    public void seekTo(int target) {
        handles.endStartup();
        // 回退可能离开已保留的缓冲区，不能沿用上一次读到片尾的标记。
        if (target < getCurrentPosition()) loadedToEnd = false;
        player.seekTo(target);
        // Media3 同步接受目标位置，缓冲期间也可以登记播放意图。
        post(() -> {
            if (released || seekDone == null) return;
            seekDone.run();
            if (player.getPlaybackState() == Player.STATE_BUFFERING) viewer.waitForVideo();
        });
    }

    void release() {
        if (released) return;
        released = true;
        player.removeListener(this);
        handles.release(read);
        player.release();
    }
}
