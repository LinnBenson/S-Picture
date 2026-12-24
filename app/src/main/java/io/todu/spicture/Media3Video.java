package io.todu.spicture;

import android.view.TextureView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MediaSourceEventListener;

/** 视频由独立加载线程预读，播放器根据剩余缓冲决定何时继续读取。 */
final class Media3Video extends TextureView implements VideoControl, Player.Listener {
    static final int DEFAULT_BUFFER_SECONDS = 120;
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
    private NetworkVideoBuffer networkBuffer;
    private boolean background;
    private static final SeekParameters NEAR_SYNC = new SeekParameters(0, 350000);
    Media3Video(Viewer viewer) {
        super(viewer.g);
        this.viewer = viewer;
        read.startup = viewer.startup;
        media = viewer.m;
        var control = bufferControl();
        setOpaque(false);
        Server server = viewer.videoServer;
        if (media.uri == null && server != null) {
            var blocks = viewer.videoRanges;
            if (media.size >= (8L << 20)) {
                handles.streamBytes = networkBuffer.windowBytes();
                handles.index = new VideoIndex(handles.streamBytes * 2);
                handles.index.inspect(server, media.remote, media.size, blocks);
            }
            handles.policy = networkBuffer.reads;
            if (server.dav != null && handles.policy.lanes() > 1 && media.size >= (1L << 20) && WebDav.strong(media.remoteTag))
                handles.dav = new DavVideo(server, media, handles.policy);
            handles.startup = server.startVideo(media, blocks, handles.policy, true);
            long gap = blocks.afterCached(0);
            if (gap < media.size && gap <= handles.streamBytes + VideoRanges.BLOCK
                    && (gap == 0 || handles.startup == null))
                handles.prime(server.source(media.remote, media.size, read).reuse(blocks), viewer.g.io);
        }
        // 首选解码器初始化失败时继续尝试设备提供的其他解码器。
        var renderers = new DefaultRenderersFactory(viewer.g).setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(viewer.g, renderers).setLoadControl(control).build();
        player.addListener(this);
        if (viewer.startup != null) player.addAnalyticsListener(viewer.startup);
        player.setVideoTextureView(this);
    }

    private DefaultLoadControl bufferControl() {
        // 自动模式为一次快进预留余量，手动模式按所选时长控制预读上限。
        int skip = viewer.g.prefs.getInt(Playback.SKIP_KEY, Playback.DEFAULT_SKIP);
        int low = (Math.max(10, Math.min(skip, 60)) + 10) * 1000;
        int high = low + 15000;
        int seconds = media.remote == null ? 0 : viewer.g.prefs.getInt(BUFFER_KEY, DEFAULT_BUFFER_SECONDS);
        if (seconds >= MIN_BUFFER && seconds <= MAX_BUFFER) {
            high = seconds * 1000;
            low = high - Math.min(15000, high / 4);
        }
        if (media.uri == null) {
            Server server = viewer.videoServer;
            var setting = server != null && server.dav != null ? NetworkConcurrency.DAV_PLAY
                    : server != null && server.sftp() ? NetworkConcurrency.SFTP_PLAY : NetworkConcurrency.SMB_PLAY;
            networkBuffer = new NetworkVideoBuffer(media.size, media.duration, low, high,
                    setting.read(viewer.g.prefs));
            return networkBuffer;
        }
        return new DefaultLoadControl.Builder()
                .setBufferDurationsMs(low, high, 600, 2500)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setTargetBufferBytes(Math.min(VideoBufferPolicy.current(media.size, media.duration, 0).bytes(), 64 << 20))
                .build();
    }

    private void updateDuration() {
        int duration = getDuration();
        if (duration <= 0) return;
        media.duration = duration;
        if (networkBuffer == null) return;
        networkBuffer.duration(duration);
        enableParallelReads();
    }

    private void enableParallelReads() {
        if (released || networkBuffer == null || background || handles.paused
                || viewer.videoServer == null || viewer.videoRanges == null) return;
        if (handles.startup != null) return;
        handles.startup = viewer.videoServer.startVideo(media, viewer.videoRanges, handles.policy, false);
    }

    void background(boolean hidden) {
        if (networkBuffer == null || released) return;
        background = hidden;
        networkBuffer.visibility(hidden);
        if (hidden) {
            pauseReads(true);
            if (handles.index != null) handles.index.stop();
        } else {
            pauseReads(!player.getPlayWhenReady());
            updateDuration();
        }
    }

    void trimBuffers() {
        if (networkBuffer != null && !released) {
            handles.quiet();
            networkBuffer.trim();
        }
        if (handles.index != null) handles.index.stop();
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
        if (!released && viewer.video == this) {
            updateDuration();
            if (viewer.videoBar != null) viewer.videoBar.updateBuffer();
        }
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
                updateDuration();
                viewer.prepared(this, this);
            }
        } else if (state == Player.STATE_ENDED && viewer.playback != null) {
            handles.quiet();
            viewer.playback.complete();
        }
    }

    @Override
    public void onRenderedFirstFrame() {
        if (released || viewer.video != this) return;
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
    private void pauseReads(boolean paused) {
        handles.paused = paused;
        if (handles.policy == null) return;
        handles.policy.pause(paused);
        if (paused) handles.quiet();
        else enableParallelReads();
    }

    public void start() { pauseReads(background); player.play(); }
    public void pause() { pauseReads(true); player.pause(); }
    public void volume(float value) { player.setVolume(value); }
    public void onSeek(Runnable done) { seekDone = done; }

    public void seekTo(int target) {
        seekTo(target, false);
    }

    void seekTo(int target, boolean playing) {
        int from = getCurrentPosition();
        // 命中前向缓冲时直接定位，避免选择缓冲区外的下一关键帧。
        boolean buffered = target >= from && target <= player.getBufferedPosition();
        boolean fast = !buffered && VideoBufferPolicy.fastSeek(playing, from, target, getDuration());
        player.setSeekParameters(fast ? NEAR_SYNC : SeekParameters.EXACT);
        // 回退可能离开已保留的缓冲区，不能沿用上一次读到片尾的标记。
        if (target < from) loadedToEnd = false;
        if (networkBuffer != null && !buffered) {
            handles.quiet();
            networkBuffer.reads.seek();
            if (handles.index != null) handles.index.stop();
            enableParallelReads();
            viewer.g.net.previews.prioritizeSeek();
        }
        player.seekTo(target);
        if (media.uri == null) {
            // 在播放器线程处理完定位后检查旧读取。命中缓冲时加载线程没有被中断。
            player.createMessage((type, payload) -> handles.checkInterrupted(read)).send();
        }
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
