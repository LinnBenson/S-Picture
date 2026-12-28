package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.*;

/** 一个播放器只绑定一组控件，播放进度与后台预读进度分开刷新。 */
final class Playback implements SeekController.Output {
    static final String OPEN_MUTED = "videoOpenMuted";
    static final String AUTO_PLAY = "videoAutoPlay";
    static final String AUTO_LOOP = "videoAutoLoop";
    static final String SWIPE_SEEK = "videoSwipeSeek";
    static final String SWIPE_RATE = "videoSwipeSeekRate";
    static final int MAX_RATE_STEPS = 24;
    static final String SKIP_KEY = "videoSkipSeconds";
    static final boolean DEFAULT_AUTO_PLAY = true;
    static final boolean DEFAULT_AUTO_LOOP = true;
    static final boolean DEFAULT_OPEN_MUTED = false;
    static final boolean DEFAULT_SWIPE_SEEK = true;
    static final int DEFAULT_SKIP = 15;
    private final Viewer viewer;
    private View video;
    private final Gallery g;
    private final TextView elapsed, duration;
    private final VideoSeekBar seek;
    private final VideoPlayButton toggle;
    private final ImageView sound, zoom;
    private final View.OnLayoutChangeListener videoLayout =
            (v, l, t, r, b, ol, ot, or, ob) -> viewerLayoutChanged();
    private final VideoSkipButton backward, forwardButton;
    private VideoControl player;
    final FrameLayout playSlot;
    private LinearLayout timeline, buttons;
    private final SeekController position = new SeekController(this);
    private long lastAdvance, lastBarSeek;
    private final Runnable finishBarSeek = this::finishBarSeek;
    private static final int CLOCK_SP = 11;
    private int displayedSecond, compactClockWidth;
    private TextView scanLabel, skipLabel;
    private long skippedMillis;
    private boolean skipForward;
    private final Runnable hideSkip = this::clearSkip;
    private int scanTarget, scanStep, scanCount, swipeStart, swipeRange;
    private final Runnable scanTick = this::advanceScan;
    private final Runnable tick = this::update;
    private final Runnable bufferTick = this::updateBuffer;

    // 打开视频时先创建控制栏，播放器就绪后原位接入，避免首帧前出现空白区域。
    Playback(Viewer viewer) {
        this.viewer = viewer;
        g = viewer.g;
        toggle = new VideoPlayButton(g, this::toggle);
        playSlot = new FrameLayout(g);
        // 播放、暂停、重播和缓冲共用透明占位，切换时不改变按钮位置。
        playSlot.addView(toggle);
        toggle.setEnabled(false);
        int known = (int) Math.min(Integer.MAX_VALUE, Math.max(0, viewer.m.duration));
        duration = clock(known);
        elapsed = clock(0);

        seek = new VideoSeekBar(g);
        seek.setMax(known);
        seek.setEnabled(false);
        seek.setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
                    private boolean tracking;
                    private long nextPreview;

                    public void onProgressChanged(SeekBar s, int pos, boolean user) {
                        // 圆点和轨道由画布绘制，进度变化时主动重绘，不依赖系统滑块或视频预览刷新。
                        s.invalidate();
                        if (!user) return;
                        showTime(pos);
                        // 键盘和无障碍操作没有触摸结束事件。
                        if (tracking) {
                            long now = android.os.SystemClock.uptimeMillis();
                            if (video instanceof VideoView && now >= nextPreview) {
                                position.preview(pos);
                                nextPreview = now + 120;
                            }
                        } else {
                            position.seek(pos);
                            reflect();
                        }
                    }

                    public void onStartTrackingTouch(SeekBar s) {
                        clearSkip();
                        g.root.removeCallbacks(finishBarSeek);
                        tracking = true;
                        nextPreview = android.os.SystemClock.uptimeMillis() + 120;
                        position.beginDrag();
                    }

                    public void onStopTrackingTouch(SeekBar s) {
                        tracking = false;
                        // 第一次点击立即跳转。连续点选时只给后续目标留一个短暂的合并窗口。
                        long now = android.os.SystemClock.uptimeMillis();
                        if (video instanceof Media3Video && now - lastBarSeek < 250)
                            g.root.postDelayed(finishBarSeek, 100);
                        else finishBarSeek();
                        lastBarSeek = now;
                    }
                });

        sound = g.button(R.drawable.ic_volume, tr(R.string.ui_mute), this::toggleSound);
        int setting = g.prefs.getInt(SKIP_KEY, DEFAULT_SKIP);
        // 关闭双击手势时仍保留独立的十秒跳转键。
        int seconds = setting > 0 ? setting : 10;
        zoom = g.button(R.drawable.ic_video_fill, tr(R.string.ui_fill_screen), viewer.gestures::toggleVideoFill);
        zoom.setEnabled(false);
        backward = skipButton(false, seconds);
        forwardButton = skipButton(true, seconds);
        bindClock(elapsed, backward, false, seconds);
        bindClock(duration, forwardButton, true, seconds);
        arrange();
        soundState();
    }

    private void finishBarSeek() {
        if (viewer.playback != this || viewer.player != player) return;
        position.endDrag(seek.getProgress());
        reflect();
    }

    void attach(View video, VideoControl player, boolean autoStart) {
        this.video = video;
        this.player = player;
        toggle.setEnabled(true);
        backward.setEnabled(true);
        forwardButton.setEnabled(true);
        if (viewer.floatingButton != null) viewer.floatingButton.setEnabled(true);
        zoom.setEnabled(true);
        enableClockActions(!viewer.floating.active());
        video.addOnLayoutChangeListener(videoLayout);
        viewerLayoutChanged();
        refreshDuration();
        seek.setEnabled(seek.getMax() > 0);
        player.onSeek(
                () -> {
                    if (viewer.playback != this || viewer.player != player) return;
                    viewer.videoLoading(false);
                    if (video instanceof VideoView) viewer.videoFrame(video);
                    position.settled();
                    updateBuffer();
                    if (!position.busy() && !position.playing()) update();
                    reflect();
                });
        // 仅在暂停打开本机视频时定位首帧，自动播放不再多做一次定位。
        updateBuffer();
        if (video instanceof VideoView && !autoStart) position.seek(1);
        reflect();
    }

    private VideoSkipButton skipButton(boolean forward, int seconds) {
        var button = new VideoSkipButton(g, forward, seconds, () -> skip(forward, seconds));
        bindScan(button, forward, seconds);
        return button;
    }

    private void bindScan(View button, boolean forward, int seconds) {
        button.setOnLongClickListener(v -> {
            // 无障碍长按没有配对的抬手事件，按一次跳转处理。
            if (v.isPressed()) beginScan(forward);
            else skip(forward, seconds);
            return true;
        });
        button.setOnKeyListener((v, key, event) -> {
            if (event.getAction() == KeyEvent.ACTION_UP) endScan();
            return false;
        });
        button.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) endScan();
            return false;
        });
    }

    // 主窗口的时间数字兼作跳转键，小窗仍由独立按钮处理。
    private void bindClock(TextView clock, VideoSkipButton button, boolean forward, int seconds) {
        g.taps.bind(clock, v -> {
            if (player != null && !viewer.floating.active()) skip(forward, seconds);
        });
        bindScan(clock, forward, seconds);
        androidx.core.view.ViewCompat.replaceAccessibilityAction(clock,
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                button.getContentDescription(), null);
    }

    private void enableClockActions(boolean enabled) {
        for (TextView clock : new TextView[] {elapsed, duration}) {
            clock.setClickable(enabled);
            clock.setLongClickable(enabled);
            clock.setFocusable(enabled);
        }
    }

    // 两侧时间等宽，播放键与进度轨道始终对齐。折叠时只改变剩余空间。
    private void arrange() {
        timeline = new LinearLayout(g) {
            @Override protected void onMeasure(int width, int height) {
                // 长视频和大字号下优先留出拖动空间，时间文字随剩余宽度缩放。
                int space = MeasureSpec.getSize(width) - getPaddingLeft() - getPaddingRight();
                int clockWidth = viewer.floating.active()
                        ? Math.min(elapsed.getMaxWidth(), Math.max(0, (space - g.dp(52)) / 2))
                        : measureCapsule(Math.max(0, space));
                elapsed.getLayoutParams().width = clockWidth;
                duration.getLayoutParams().width = clockWidth;
                super.onMeasure(width, height);
            }
        };
        timeline.setGravity(CENTER_VERTICAL);

        timeline.addView(elapsed, -2, -1);
        g.flex(timeline, seek);
        timeline.addView(duration, -2, -1);

        // 小窗保留双排布局，中间三键紧靠，左右留白随窗口伸缩。
        buttons = new LinearLayout(g) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
                // 极窄小窗先收掉空白，再缩小按键，隐藏的缩放键仍占位以保持居中。
                int width = Math.min(g.dp(52), Math.max(0, available / 5));
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (!(child instanceof Space)) child.getLayoutParams().width = width;
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        bindWindow();
    }

    // 窄屏先让时间文字自动缩小，再按剩余宽度同步收窄按钮和进度条。
    private int measureCapsule(int space) {
        int size = g.dp(48);
        int track = g.dp(52);
        int desired = elapsed.getMaxWidth();
        int minimum = Math.min(desired, compactClockWidth);
        int clock = Math.min(desired, Math.max(minimum, (space - 3 * size - track) / 2));
        clock = Math.min(clock, space / 5);
        int button = Math.min(size, Math.round((space - 2 * clock) * (float) size / (3 * size + track)));
        if (playSlot.getLayoutParams().width != button) {
            playSlot.getLayoutParams().width = button;
            sound.getLayoutParams().width = button;
            zoom.getLayoutParams().width = button;
            insetIcon(toggle, button, 24);
            insetIcon(sound, button, 22);
            insetIcon(zoom, button, 20);
        }
        return clock;
    }

    private void insetIcon(View icon, int width, int iconDp) {
        int side = Math.min(g.dp(iconDp), width * 3 / 5);
        int x = (width - side) / 2;
        int y = (g.dp(48) - side) / 2;
        icon.setPadding(x, y, x, y);
    }

    // 只迁移现有控件，切换小窗时保留播放位置、缓冲及拖动回调。
    void bindWindow() {
        boolean compact = viewer.floating.active();
        var target = compact ? viewer.floating.window.bar : viewer.controls;
        if (timeline.getParent() == target) return;
        seek.removeCallbacks(tick);
        seek.removeCallbacks(bufferTick);
        clearSkip();
        detachBars();
        toggle.settle();
        styleControls(compact);
        enableClockActions(!compact && player != null);
        if (compact) bindFloating(target);
        else bindCapsule(target);
        sizeClocks();
        if (player != null) {
            updateBuffer();
            update();
        }
    }

    private void detachBars() {
        if (timeline.getParent() instanceof ViewGroup host) host.removeView(timeline);
        if (buttons.getParent() instanceof ViewGroup host) host.removeView(buttons);
        buttons.removeAllViews();
        timeline.removeView(playSlot);
        timeline.removeView(sound);
        timeline.removeView(zoom);
    }

    private void bindCapsule(LinearLayout target) {
        int size = g.dp(48);
        zoom.setVisibility(View.VISIBLE);
        g.pad(toggle, 12, 12);
        g.pad(sound, 13, 13);
        g.pad(zoom, 14, 14);
        g.pad(seek, 7, 0);
        timeline.addView(playSlot, 0, new LinearLayout.LayoutParams(size, size));
        timeline.addView(zoom, size, size);
        timeline.addView(sound, size, size);
        target.addView(timeline, -1, size);
    }

    private void bindFloating(LinearLayout target) {
        zoom.setVisibility(View.INVISIBLE);
        g.pad(toggle, 11, 11);
        g.pad(sound, 11, 11);
        g.pad(seek, 9, 0);
        buttons.addView(sound, 0, -1);
        g.flex(buttons, new Space(g));
        buttons.addView(backward, 0, -1);
        buttons.addView(playSlot, 0, -1);
        buttons.addView(forwardButton, 0, -1);
        g.flex(buttons, new Space(g));
        buttons.addView(zoom, 0, -1);
        target.addView(timeline, -1, g.dp(34));
        target.addView(buttons, -1, g.dp(42));
    }

    // 悬浮小窗仍使用深色渐变，返回详情时恢复主题前景。
    private void styleControls(boolean compact) {
        int ink = compact ? Color.WHITE : Screen.INK;
        toggle.color(g, ink);
        g.tint(sound, ink);
        g.tint(zoom, ink);
        backward.color(ink);
        forwardButton.color(ink);
        elapsed.setTextColor(ink);
        duration.setTextColor(ink);
        seek.style(compact);
        elapsed.setGravity(compact ? START | CENTER_VERTICAL : CENTER);
        duration.setGravity(compact ? END | CENTER_VERTICAL : CENTER);
        g.pad(timeline, compact ? 8 : 0, 0);
    }

    private void sizeClocks() {
        String sample = duration.getText().toString();
        var paint = new android.graphics.Paint(elapsed.getPaint());
        paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                CLOCK_SP, g.getResources().getDisplayMetrics()));
        int width = (int) Math.ceil(paint.measureText(sample)) + g.dp(2);
        // 按实际时长预留小时位，避免大字号把窄分屏的进度条挤掉。
        paint.setTextSize(g.dp(9));
        compactClockWidth = (int) Math.ceil(paint.measureText(sample)) + g.dp(2);
        if (viewer.floating.active()) width = Math.min(width, g.dp(62));
        else width = Math.max(width, g.dp(38));
        elapsed.setWidth(width);
        duration.setWidth(width);
    }

    private void showTime(int ms) {
        if (displayedSecond == ms / 1000) return;
        displayedSecond = ms / 1000;
        elapsed.setText(Media.clock(ms));
    }

    // 只在控件下方压暗画面，黑边保持纯黑，底部仍可透出视频。
    static GradientDrawable controlShade() {
        var shade = new GradientDrawable();
        shade.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
        shade.setColors(new int[] {0x00000000, 0x78000000, 0x94000000},
                new float[] {0f, .32f, 1f});
        return shade;
    }

    private TextView clock(int ms) {
        var text = g.label(Media.clock(ms), CLOCK_SP, true);
        text.setMaxLines(1);
        int max = Math.round(text.getTextSize());
        text.setAutoSizeTextTypeUniformWithConfiguration(Math.min(g.dp(8), max - 1), max, 1,
                android.util.TypedValue.COMPLEX_UNIT_PX);
        text.setFontFeatureSettings("tnum");
        return text;
    }

    boolean playing() {
        return position.playing();
    }

    void restorePosition(int time) {
        position.seek(time);
    }

    private void toggleSound() {
        viewer.muted = !viewer.muted;
        viewer.volume();
        soundState();
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            sound.animate().cancel();
            sound.setAlpha(.45f);
            sound.animate().alpha(1f).setDuration(120).setInterpolator(PageMotion.EASE).start();
        }
    }

    private void soundState() {
        g.icon(sound, viewer.muted ? R.drawable.ic_mute : R.drawable.ic_volume);
        sound.setContentDescription(viewer.muted ? tr(R.string.ui_unmute) : tr(R.string.ui_mute));
    }

    void showLoading(boolean active) {
        int visibility = active ? View.INVISIBLE : View.VISIBLE;
        if (toggle.getVisibility() == visibility) return;
        toggle.settle();
        toggle.setVisibility(visibility);
    }

    void reflect() {
        toggle.state(position.playing(), position.ended(), !viewer.floating.active() && !viewer.dark);
    }

    void toggle() {
        position.toggle();
        reflect();
    }

    // 连续双击以尚未完成的目标为基准，避免旧帧位置覆盖用户的下一次跳转。
    void skip(boolean forward) {
        skip(forward, g.prefs.getInt(SKIP_KEY, DEFAULT_SKIP));
    }

    private void skip(boolean forward, int seconds) {
        int duration = player.getDuration();
        if (seconds <= 0 || duration <= 0) return;
        int from =
                position.busy() || position.ended()
                        ? seek.getProgress()
                        : player.getCurrentPosition();
        long requested = from + (forward ? 1L : -1L) * seconds * 1000;
        int target = (int) Math.max(0, Math.min(duration - 1L, requested));
        long distance = Math.max(0, forward ? (long) target - from : (long) from - target);
        showSkip(forward, distance);
        if (distance == 0) return;
        seek.setProgress(target);
        showTime(target);
        position.seek(target);
        reflect();
    }

    private TextView feedbackLabel() {
        var label = g.label("", 16, true);
        label.setTextColor(Color.WHITE);
        label.setBackground(g.shape(0xaa000000, 18));
        g.pad(label, 16, 9);
        var params = new FrameLayout.LayoutParams(-2, -2, TOP | CENTER_HORIZONTAL);
        boolean compact = viewer.floating.active();
        params.topMargin = g.dp(compact ? 18 : 44);
        if (compact) g.pad(label, 10, 4);
        FrameLayout host = compact ? viewer.floating.window : viewer.canvas;
        host.addView(label, params);
        return label;
    }

    // 同向双击复用提示，只累加实际跳转距离，不计入正常播放经过的时间。
    private void showSkip(boolean forward, long distance) {
        if (skipLabel == null) skipLabel = feedbackLabel();
        if (skipForward != forward) skippedMillis = 0;
        skipForward = forward;
        skippedMillis += distance;
        if (skippedMillis == 0) {
            skipLabel.setText(forward ? tr(R.string.ui_end_of_video) : tr(R.string.ui_start_of_video));
        } else {
            String seconds = skippedMillis < 1000 ? tr(R.string.ui_under_1) : Long.toString(skippedMillis / 1000);
            skipLabel.setText((forward ? tr(R.string.ui_forward) : tr(R.string.ui_back)) + seconds + tr(R.string.ui_seconds_unit));
        }
        skipLabel.removeCallbacks(hideSkip);
        skipLabel.postDelayed(hideSkip, 1200);
    }

    private void clearSkip() {
        if (skipLabel == null) return;
        skipLabel.removeCallbacks(hideSkip);
        if (skipLabel.getParent() instanceof ViewGroup host) host.removeView(skipLabel);
        skipLabel = null;
        skippedMillis = 0;
    }

    // 长按和横滑共用进度条的定位队列，保留手势开始前的播放状态。
    private boolean startScan() {
        if (scanLabel != null || player.getDuration() <= 0) return false;
        scanTarget = position.busy() || position.ended()
                ? seek.getProgress() : player.getCurrentPosition();
        g.root.removeCallbacks(finishBarSeek);
        position.beginDrag();
        clearSkip();
        scanLabel = feedbackLabel();
        return true;
    }

    void beginScan(boolean forward) {
        if (!startScan()) return;
        scanStep = forward ? 2000 : -2000;
        scanCount = 0;
        advanceScan();
    }

    // 每档为 0.5x，默认两档对应原来的横滑距离。
    static int swipeRateSteps(android.content.SharedPreferences prefs) {
        return Math.max(1, Math.min(MAX_RATE_STEPS, prefs.getInt(SWIPE_RATE, 2)));
    }

    void beginSwipe() {
        if (!startScan()) return;
        swipeStart = scanTarget;
        swipeRange = Math.round(Math.min(player.getDuration(), 120000) * swipeRateSteps(g.prefs) * 0.5f);
    }

    // 横滑时只更新目标时间，松手后再请求对应的视频片段。
    void swipe(float fraction) {
        if (scanLabel == null) return;
        long target = (long) swipeStart + Math.round(fraction * swipeRange);
        int next = (int) Math.max(0, Math.min(player.getDuration() - 1L, target));
        if (next == scanTarget && scanLabel.length() > 0) return;
        scanTarget = next;
        seek.setProgress(next);
        String time = Media.clock(next);
        showTime(scanTarget);
        scanLabel.setText((next == swipeStart ? "" : next > swipeStart ? tr(R.string.ui_seek_forward_hint) : tr(R.string.ui_seek_backward_hint)) + time);
    }

    void finishSwipe(boolean cancel) {
        if (cancel) swipe(0);
        endScan();
    }

    private void advanceScan() {
        if (scanLabel == null) return;
        int last = Math.max(0, player.getDuration() - 1);
        scanTarget = (int) Math.max(0, Math.min(last, (long) scanTarget + scanStep));
        seek.setProgress(scanTarget);
        String time = Media.clock(scanTarget);
        showTime(scanTarget);
        scanLabel.setText((scanStep > 0 ? tr(R.string.ui_seek_forward_hint) : tr(R.string.ui_seek_backward_hint)) + time);
        // 网络视频降低预览频率，避免反复取消尚未完成的分段读取。
        if (viewer.m.remote == null || scanCount++ % 4 == 0) position.preview(scanTarget);
        if (scanStep > 0 ? scanTarget < last : scanTarget > 0)
            scanLabel.postDelayed(scanTick, 250);
    }

    void endScan() {
        if (scanLabel == null) return;
        clearScan();
        position.endDrag(scanTarget);
        reflect();
    }

    private void clearScan() {
        if (scanLabel == null) return;
        scanLabel.removeCallbacks(scanTick);
        if (scanLabel.getParent() instanceof ViewGroup host) host.removeView(scanLabel);
        scanLabel = null;
    }

    void pause() {
        position.pause();
        endScan();
        reflect();
    }

    @Override
    public void pausePlayer() {
        g.net.previews.playback(this, false);
        seek.removeCallbacks(tick);
        viewer.videoLoading(false);
        player.pause();
        updateBuffer();
    }

    @Override
    public void seekFrame(int target) {
        viewer.videoSeeking();
        if (video instanceof Media3Video remote) {
            // 跨出当前缓冲段后，旧进度不能继续表示新位置的可播放范围。
            if (target < player.getCurrentPosition() || target > remote.bufferedPosition())
                seek.bufferTo(target);
            remote.seekTo(target, position.playing());
            return;
        } else {
            seek.bufferTo(target);
            viewer.waitForVideo();
        }
        player.seekTo(target);
    }

    @Override
    public void startPlayer() {
        g.net.previews.playback(this, true);
        if (!(video instanceof Media3Video)) viewer.waitForVideo();
        lastAdvance = android.os.SystemClock.uptimeMillis();
        player.start();
        update();
    }

    void complete() {
        if (position.busy()) return;
        viewer.videoLoading(false);
        // 沿用异步定位流程，回到片头期间若用户暂停，定位完成后不会继续播放。
        if (position.playing() && g.prefs.getBoolean(AUTO_LOOP, DEFAULT_AUTO_LOOP)) {
            position.seek(0);
            return;
        }
        g.net.previews.playback(this, false);
        position.complete();
        // 循环播放已在上方进入定位流程。自然结束时保留播放器和末帧供再次播放。
        if (video instanceof Media3Video remote) {
            remote.pause();
            remote.trimBuffers();
        } else if (video instanceof MpgVideo mpg) mpg.finishReads();
        if (viewer.videoRanges != null) viewer.videoRanges.trim(false);
        seek.removeCallbacks(tick);
        seek.removeCallbacks(bufferTick);
        seek.bufferTo(seek.getMax());
        seek.setProgress(seek.getMax());
        showTime(seek.getMax());
        // 全屏结束时先切到重播图标，再显示操作栏。
        reflect();
        if (!viewer.floating.active()) {
            if (viewer.dark && viewer.info == null) viewer.toggleBars();
            else viewer.style();
        }
    }

    void refreshDuration() {
        int length = player.getDuration();
        if (length <= 0 || length == seek.getMax()) return;
        setDuration(length);
        updateBuffer();
    }

    private void setDuration(int length) {
        seek.setMax(length);
        seek.setEnabled(player != null);
        duration.setText(Media.clock(length));
        sizeClocks();
    }

    private void update() {
        seek.removeCallbacks(tick);
        if (viewer.video != video || position.busy() || position.ended()) return;
        int pos = player.getCurrentPosition();
        long now = android.os.SystemClock.uptimeMillis();
        if (pos != seek.getProgress()) {
            lastAdvance = now;
            if (!(video instanceof Media3Video remote) || remote.hasFrame() && !remote.buffering())
                viewer.videoLoading(false);
        } else if (video instanceof VideoControl && position.playing() && now - lastAdvance > 800) {
            // 自定义数据源不一定会收到系统缓冲事件。
            viewer.videoLoading(true);
        }
        seek.setProgress(pos);
        if (video instanceof MpgVideo mpg && viewer.m.uri == null)
            seek.bufferTo(mpg.bufferedPosition(pos));
        else if (video instanceof Media3Video remote && viewer.m.uri == null)
            seek.bufferTo(remote.bufferedPosition());
        showTime(pos);
        if (position.playing()) {
            seek.postDelayed(tick, 200);
        }
    }

    // 暂停时仍可能预读。仅加载期间轮询，停止加载时由监听器补上最后一次更新。
    void updateBuffer() {
        seek.removeCallbacks(bufferTick);
        if (viewer.videoBar != this) return;
        if (viewer.m.uri != null) {
            // 本机文件和已经下载完的原片可以直接读取到末尾。
            seek.bufferTo(seek.getMax());
            return;
        }
        if (viewer.video instanceof MpgVideo mpg && player != null) {
            seek.bufferTo(mpg.bufferedPosition(player.getCurrentPosition()));
            return;
        }
        if (!(viewer.video instanceof Media3Video remote)) return;
        int length = remote.getDuration();
        if (length > 0 && length != seek.getMax()) setDuration(length);
        seek.bufferTo(remote.bufferedPosition());
        // 播放时共用进度刷新，首帧前、暂停和定位期间单独跟踪预读。
        if (remote.loading() && (player == null || !position.playing() || position.busy()))
            seek.postDelayed(bufferTick, 350);
    }

    private void viewerLayoutChanged() {
        if (video == viewer.video && !viewer.floating.active()) viewer.gestures.videoLayout();
    }

    void zoomState(boolean enlarged) {
        if (zoom.isSelected() == enlarged) return;
        zoom.setSelected(enlarged);
        g.icon(zoom, enlarged ? R.drawable.ic_video_fit : R.drawable.ic_video_fill);
        zoom.setContentDescription(enlarged ? tr(R.string.ui_fit_to_screen) : tr(R.string.ui_fill_screen));
    }

    void release() {
        toggle.settle();
        if (viewer.floatingButton != null) viewer.floatingButton.setEnabled(false);
        g.net.previews.playback(this, false);
        g.root.removeCallbacks(finishBarSeek);
        if (video != null) video.removeOnLayoutChangeListener(videoLayout);
        clearSkip();
        clearScan();
        seek.removeCallbacks(bufferTick);
        seek.removeCallbacks(tick);
        if (player != null) player.onSeek(null);

        detachBars();
    }
}
