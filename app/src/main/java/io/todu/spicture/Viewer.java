package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.view.*;
import android.widget.*;

import com.bumptech.glide.Glide;

/** 详情页只有一个正在展示的媒体，左右邻图按内存预算预解码。 */
final class Viewer {
    final Gallery g;
    final PhotoHdr hdr = new PhotoHdr();
    // Android 14 在退出实况播放或编辑后复用当前页的过渡图。
    private Bitmap hdrBase;
    private int measuredWidth, measuredHeight;
    private android.graphics.Insets safe = android.graphics.Insets.NONE;
    final FrameLayout layer, canvas, mediaLayer;
    final FrostedStage stage;
    int index;
    private int alignedIndex = -1;
    boolean dark, muted, resized;
    private final boolean waterfall;
    private boolean autoStart;
    final FloatingVideo floating = new FloatingVideo(this);
    private int resumeTime;
    View video;
    private final DetailLoading loading = new DetailLoading(this);
    private FirstVideoFrame frameListener;
    private boolean openingVideo;
    VideoStartup startup;
    VideoControl player;
    Server videoServer;
    VideoRanges videoRanges;
    private java.io.File heldDownload;
    Media m;
    LinearLayout top, controls, shortcuts;
    private ImageView favorite;
    private TextView counter, filename;
    ImageView image, liveBadge;
    private ImageView previous, next, preview;
    TextView state;
    // 控制栏从加载开始就存在，手势和悬浮窗只使用已就绪的播放器。
    Playback videoBar, playback;
    ImageView floatingButton;
    Motion motion;
    AppSheet info;
    final MediaDetails details = new MediaDetails();
    final ViewerTransition transition = new ViewerTransition(this);
    final PhotoGestures gestures;
    final ZoomPhoto zoomPhoto = new ZoomPhoto(this);
    final OriginalWindow originals;
    PhotoEditor editor;
    private PhotoAnimation animation;

    Viewer(Gallery g, int index) {
        originals = new OriginalWindow(this, g);
        this.g = g;
        this.index = index;
        waterfall = g.grid.getAdapter() instanceof Tiles tiles && tiles.water;
        if (waterfall) {
            // 不让惯性滚动和异步测量在大图背后改变各列的起点。
            g.grid.stopScroll();
            g.grid.suppressLayout(true);
        }
        layer =
                new FrameLayout(g) {
                    @Override
                    protected void onMeasure(int w, int h) {
                        int width = MeasureSpec.getSize(w), height = MeasureSpec.getSize(h);
                        // 在测量子视图之前确定布局，旋转首帧就按新窗口预留空间。
                        if (width != measuredWidth || height != measuredHeight) {
                            measuredWidth = width;
                            measuredHeight = height;
                            if (controls != null) resizeControls();
                        }
                        super.onMeasure(w, h);
                    }
                };
        // 系统栏临时滑出时仍使用稳定边距，仅控件避让，媒体铺满窗口。
        layer.setOnApplyWindowInsetsListener((view, insets) -> {
            var next = g.safeArea(insets);
            if (!safe.equals(next)) {
                safe = next;
                fitLayer();
                if (controls != null) resizeControls();
            }
            return insets;
        });
        stage = new FrostedStage(this);
        canvas = new FrameLayout(g);
        // 翻页移动整个画布，缩放仅作用于媒体和预览，加载指示器保持原尺寸。
        mediaLayer = new FrameLayout(g);
        layer.addView(stage);
        stage.addView(canvas);
        g.root.setClipToPadding(false);
        g.root.addView(layer);
        layer.requestApplyInsets();
        gestures = new PhotoGestures(this);
        mediaLayer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> gestures.videoLayout());
        layer.setOnTouchListener(gestures);
        g.taps.bind(layer, v -> toggleBars());
        stage.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (r - l != or - ol) offset(0);
                });
    }

    void pause() {
        autoStart = false;
        endLive();
        if (playback != null) playback.pause();
    }

    void stop() {
        if (editor != null) editor.detach();
        clearPage(false);
        originals.clear();
    }

    private void clearPage(boolean turning) {
        zoomPhoto.clear();
        boolean retain = turning && !resized && animation == null && originals.remember(m, image);
        MediaLoad.cancelNeighbor(previous);
        MediaLoad.cancelNeighbor(next);
        MediaLoad.cancelNeighbor(preview);
        if (animation != null) animation.close();
        animation = null;
        transition.cancel();
        gestures.cancelTap();
        if (motion != null) {
            motion.release();
            motion = null;
        }
        hdr.reset(g);
        hdrBase = null;
        if (info != null) {
            info.dismiss();
            info = null;
        }
        if (state != null) MediaLoad.unbind(state);
        if (preview != null) preview.animate().cancel();
        for (ImageView item : new ImageView[] {retain ? null : image, preview, previous, next})
            if (item != null && !g.isDestroyed()) Glide.with(g).clear(item);
        previous = next = preview = null;
        stopMovie();
        DownloadCache.release(g, heldDownload);
        heldDownload = null;
        if (videoRanges != null) videoRanges.trim(false);
        videoRanges = null;
        floating.remove();
        resumeTime = 0;
    }

    void videoSeeking() {
        loading.restartTimeout();
    }

    void waitForVideo() {
        if (video != null) loading.waitFor(350);
    }

    void videoLoading(boolean active) {
        if (active) waitForVideo();
        else if (!openingVideo) loading.clear();
    }

    void photoLoading(ImageView target, boolean active) {
        if (target != image || m.video()) return;
        if (active) loading.waitFor(200);
        else loading.clear();
    }

    void watchTexture(TextureView view) {
        if (view == video && openingVideo) frameListener = new FirstVideoFrame(this, view);
    }

    void videoFrame(View view) {
        if (view != video || !ownsPlayback() || !openingVideo) return;
        openingVideo = false;
        if (videoServer != null) g.net.previews.videoStarting(this, false);
        // 首帧可能早于就绪事件，仍在缓冲时保留超时保护。
        if (!(view instanceof Media3Video remote) || !remote.buffering()) loading.clear();
        if (frameListener != null) frameListener.detach();
        frameListener = null;
        m.previewFailed = false;
        if (startup != null) startup.rendered();
        DetailThumbnail.video(g, m, view);
        if (preview == null) return;
        ImageView cover = preview;
        cover.animate().alpha(0).setDuration(110).withEndAction(() -> {
            if (preview == cover) removePreview();
        }).start();
    }

    // 悬浮播放器仍在输出画面，不随相册进入后台而停止预读。
    void videoBackground(boolean hidden) {
        if (hidden && floating.active()) return;
        if (video instanceof Media3Video remote) remote.background(hidden);
        else if (video instanceof MpgVideo mpg) mpg.background(hidden);
        if (hidden && videoRanges != null) videoRanges.trim(false);
    }

    void trimVideo() {
        if (videoRanges != null) videoRanges.trim(true);
        if (video instanceof Media3Video remote) remote.trimBuffers();
    }

    private void stopMovie() {
        openingVideo = false;
        if (videoServer != null) g.net.previews.videoStarting(this, false);
        if (frameListener != null) frameListener.detach();
        frameListener = null;
        loading.clear();
        if (videoBar != null) videoBar.release();
        videoBar = playback = null;
        if (video != null) {
            if (video instanceof Media3Video remote) remote.release();
            else if (video instanceof MpgVideo mpg) mpg.release();
            else ((VideoView) video).stopPlayback();
            if (video.getParent() instanceof ViewGroup parent) parent.removeView(video);
        }
        player = null;
        video = null;
    }

    void close() {
        gestures.cancel();
        stop();
        returnToAlbum();
    }

    boolean ownsPlayback() {
        return g.viewer == this || g.floatingViewer == this;
    }

    // 移除详情层，保留已转移到独立窗口的播放器和控制条。
    void detachForPlayback() {
        g.floatingViewer = this;
        transition.cancel();
        gestures.cancel();
        originals.clear();
        for (ImageView neighbor : new ImageView[] {previous, next})
            if (neighbor != null) Glide.with(g).clear(neighbor);
        previous = next = null;
        returnToAlbum();
    }

    private void returnToAlbum() {
        g.immersiveMedia(false);
        g.background(Screen.BG);
        g.root.removeView(layer);
        g.root.setClipToPadding(true);
        g.viewer = null;
        if (waterfall) g.grid.suppressLayout(false);
        g.updatePreviewVisibility();
        g.navigationSurface();
        g.resumeLibrary();
        if (m.vault != null) g.vault.refreshPending();
        alignAlbum();
        if (resized) {
            if (waterfall) restoreWaterfall();
            else {
                g.anchor = index;
                g.render();
            }
        }
    }

    // 播放期间可能横竖屏来回切换。只有最终列宽变化才重排，沿用原来可见的卡片及其偏移。
    private void restoreWaterfall() {
        var grid = g.grid;
        var tiles = (Tiles) grid.getAdapter();
        if (tiles.windowWidth == g.width()) return;
        int position = Integer.MAX_VALUE, offset = 0;
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            int row = grid.getChildAdapterPosition(child);
            if (row < 0 || row >= position || child.getBottom() <= grid.getPaddingTop()) continue;
            position = row;
            offset = child.getTop() - grid.getPaddingTop();
        }
        g.render();
        if (position < g.grid.getAdapter().getItemCount()
                && g.grid.getLayoutManager() instanceof androidx.recyclerview.widget.StaggeredGridLayoutManager flow)
            flow.scrollToPositionWithOffset(position, offset);
    }

    // 翻页到屏外项目后，在相册露出前定位，避免退出动画结束时再跳动。
    void alignAlbum() {
        // 瀑布流返回打开前的浏览位置，不跟随大图翻页。
        if (waterfall || alignedIndex == index) return;
        var adapter = (Tiles) g.grid.getAdapter();
        int row = PhotoAnchor.firstRow(adapter.rows, index);
        if (row < adapter.rows.size() && adapter.rows.get(row).text() != null) row++;
        if (row >= adapter.rows.size() || adapter.rows.get(row).index() != index
                || adapter.getItemViewType(row) != 0) return;
        // 下拉、退出动画和关闭回调可能连续触发，同一张照片只定位一次。
        if (g.grid.findViewHolderForAdapterPosition(row) == null) g.grid.scrollToPosition(row);
        alignedIndex = index;
    }

    void toggleBars() {
        gestures.cancelTap();
        if (dismissInfo()) return;
        transition.toggle();
    }

    // 图片和视频共用胶囊尺寸，底部额外避开手势区。
    private static final int CONTROL_HEIGHT = 48, CONTROL_TOP_GAP = 8;

    private int controlHeight() {
        return g.dp(CONTROL_HEIGHT) + g.dp(CONTROL_TOP_GAP) + g.dp(FrostedShell.CAPSULE_MARGIN);
    }

    private void resizeControls() {
        int side = Math.max(safe.left, safe.right);
        int inset = g.dp(Screen.GUTTER - 8) + side;
        top.setPadding(inset, safe.top, inset, 0);
        barHeight(top, g.dp(Screen.PAGE_HEADER) + safe.top);
        int available = measuredWidth - safe.left - safe.right;
        int width = Screen.PANEL_WIDTH;
        if (shortcuts != null) {
            int count = shortcuts.getChildCount();
            width = FrostedShell.capsuleWidth(count);
            // 窄屏先收紧胶囊两端，尽量为每个按钮保留完整的触控宽度。
            int space = Math.min(g.dp(width), available - 2 * g.dp(Screen.GUTTER));
            int padding = Math.max(0, Math.min(g.dp(Screen.GUTTER),
                    (space - count * g.dp(CONTROL_HEIGHT)) / 2));
            shortcuts.setPadding(padding, 0, padding, 0);
        }
        int gutter = Math.max(g.dp(Screen.GUTTER), (available - g.dp(width)) / 2);
        int margin = g.dp(FrostedShell.CAPSULE_MARGIN);
        controls.setPadding(gutter + safe.left, g.dp(CONTROL_TOP_GAP), gutter + safe.right, safe.bottom + margin);
        barHeight(controls, controlHeight() + safe.bottom);
    }

    private void barHeight(View bar, int height) {
        var params = bar.getLayoutParams();
        if (params.height == height) return;
        params.height = height;
        bar.setLayoutParams(params);
    }

    // 留白和系统栏区域随画面同步渐变，照片的透明区域始终透出同一底色。
    void fadeBackground(float light) {
        // 视频四周始终保持黑底，避免半透明底栏在画面边缘露出白色分界。
        if (m.video()) return;
        int color = androidx.core.graphics.ColorUtils.blendARGB(Color.BLACK, Screen.BG, light);
        g.root.setBackgroundColor(color);
        layer.setBackgroundColor(color);
    }

    // 查看层铺满窗口，操作控件单独避让系统栏。
    private void fitLayer() {
        var params = (FrameLayout.LayoutParams) layer.getLayoutParams();
        int left = -g.root.getPaddingLeft();
        int top = -g.root.getPaddingTop();
        int right = -g.root.getPaddingRight();
        int bottom = -g.root.getPaddingBottom();
        if (params.leftMargin == left && params.topMargin == top
                && params.rightMargin == right && params.bottomMargin == bottom) return;
        params.setMargins(left, top, right, bottom);
        layer.setLayoutParams(params);
    }

    void style() {
        style(false);
    }

    void style(boolean deferHide) {
        boolean hidden = dark;
        boolean movie = m.video();
        int color = dark ? Color.BLACK : movie ? Screen.SURFACE : Screen.BG;
        g.surfaces(0);
        g.background(color);
        if (movie && !dark) {
            g.getWindow().getInsetsController().setSystemBarsAppearance(
                    0, WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
        // 标题栏保留原有系统图标配置，视频留白独立于标题栏底色。
        layer.setBackgroundColor(movie ? Color.BLACK : color);
        if (preview != null && m.video()) preview.setBackgroundColor(Color.BLACK);
        for (View bar : new View[] {top, controls}) {
            bar.animate().cancel();
            bar.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
            // 翻页只更新内容，显隐动画统一由全屏过渡控制。
            bar.setTranslationY(0);
            bar.setAlpha(hidden ? 0f : 1f);
        }
        if (playback != null) playback.reflect();
        fitLayer();
        if (!dark || !deferHide) g.immersiveMedia(dark);
        positionLiveBadge();
        loading.position();
    }

    void show() {
        show(null);
    }

    private void show(ImageView incoming) {
        alignedIndex = -1;
        clearPage(incoming != null);
        MediaLoad.cancelNeighbor(incoming);
        stage.removeAllViews();
        canvas.removeAllViews();
        mediaLayer.removeAllViews();
        canvas.addView(mediaLayer);
        stage.addView(canvas);
        canvas.setTranslationX(0);
        gestures.reset();
        Media previousItem = m;
        Media target = m = g.photos.get(index);
        // 视频不需要接管邻图下载，在初始化播放器之前释放网络带宽。
        if (m.video()) originals.pauseAhead();
        startup = m.video() ? VideoStartup.begin(m) : null;
        autoStart = m.video() && g.prefs.getBoolean(Playback.AUTO_PLAY, Playback.DEFAULT_AUTO_PLAY);
        videoServer = m.video() && m.remote != null ? g.net.server : null;
        // 图片浏览不影响小窗。打开视频时转交播放权，同一视频沿用进度。
        Viewer small = g.floatingViewer;
        if (m.video() && small != null) {
            if (small.m.contentKey().equals(m.contentKey()) && small.playback != null) {
                resumeTime = small.player.getCurrentPosition();
                autoStart = small.playback.playing();
            }
            small.stop();
        }
        if (videoServer != null) {
            // 播放器切换时继续复用同一份索引和首段数据，不受缩略图缓存淘汰影响。
            videoRanges = videoServer.ranges(m);
        }
        if (m.remote != null) heldDownload = DownloadCache.acquire(g, m);
        // 每段视频独立读取初始音量，手动切换静音只影响当前视频。
        muted = m.video() && g.prefs.getBoolean(Playback.OPEN_MUTED, Playback.DEFAULT_OPEN_MUTED);
        boolean reuse = incoming != null && MediaLoad.ready(g, m, incoming);
        preview = reuse ? null : incoming;
        if (!reuse && preview == null && (m.video() || m.remote != null || !g.recent.source(m))) {
            var cached = new ImageView(g);
            cached.setScaleType(ImageView.ScaleType.FIT_CENTER);
            if (MediaLoad.preview(g, m, cached) || m.video()) preview = cached;
        }
        if (preview != null) {
            preview.setTranslationX(0);
            mediaLayer.addView(preview);
        }
        image = reuse ? incoming : new ImageView(g);
        image.setTranslationX(0);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription(m.name);
        mediaLayer.addView(image);
        state = g.label("", 15, true);
        state.setGravity(CENTER);
        state.setTextColor(Screen.ON_ACCENT);
        state.setBackground(g.shape(Screen.BLUE, 18));
        g.pad(state, 22, 14);
        canvas.addView(state, new FrameLayout.LayoutParams(-2, -2, CENTER));
        updateBars(previousItem);
        style();
        MediaLoad.bind(
                g,
                m,
                image,
                state,
                true,
                () -> {
                    if (m != target || g.viewer != this) return;
                    if (m.remote != null && heldDownload == null && m.uri != null)
                        heldDownload = DownloadCache.acquire(g, m);
                    if (m.video()) movie(m.uri, true);
                    else if (m.live()) showLiveBadge();
                    else if (Motion.needsDetection(m) || m.remote != null && m.motion < 0 && m.uri != null) {
                        var pairs = m.remote == null ? g.livePairs : new LivePairs(g.photos);
                        g.io.execute(
                                () -> {
                                    Motion.detect(g, target, pairs);
                                    g.runOnUiThread(
                                            () -> {
                                                if (m == target && target.live())
                                                    showLiveBadge();
                                            });
                                });
                    }
                });
        originals.focus(index);
        previous = neighbor(index - 1);
        next = neighbor(index + 1);
        offset(0);
    }

    // 仅在当前请求完成后释放预览，避免透明图片透出缩略图。
    void loaded(ImageView target) {
        loaded(target, null);
    }

    void loaded(ImageView target, Bitmap base) {
        if (target != image) return;
        loading.clear();
        m.previewFailed = false;
        Media item = m;
        Uri uri = item.uri;
        if (!item.video() && item.sourceEdge <= 0 && uri != null && !MediaFormats.specialImage(item.mime))
            g.io.execute(() -> item.readSourceEdge(g.getContentResolver(), uri));
        if (item.remote != null && !item.video()) DownloadCache.viewed(g, item);
        hdrBase = base;
        DetailThumbnail.photo(g, m, target.getDrawable());
        if (animation == null) animation = PhotoAnimation.open(this, item, target);
        if (editor == null) resumeNeighbors();
        removePreview();
    }

    void showEmbedded(Bitmap bitmap) {
        if (image.getDrawable() != null) return;
        if (preview != null && preview.getDrawable() != null) {
            var old = preview.getDrawable();
            if (Math.max(old.getIntrinsicWidth(), old.getIntrinsicHeight()) * 1.5f
                    >= Math.max(bitmap.getWidth(), bitmap.getHeight())) return;
        }
        if (preview == null) {
            preview = new ImageView(g);
            preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
            mediaLayer.addView(preview, 0);
        }
        Glide.with(g).clear(preview);
        preview.setImageBitmap(bitmap);
    }

    private void removePreview() {
        if (preview == null) return;
        ImageView old = preview;
        preview = null;
        mediaLayer.removeView(old);
        Glide.with(g).clear(old);
    }

    private void showLiveBadge() {
        top.getChildAt(1).setVisibility(View.VISIBLE);
        liveBadge.setVisibility(View.VISIBLE);
        positionLiveBadge();
    }

    // 首帧和后续布局都只避开屏幕缺口，状态栏延迟退出时图标保持原位。
    private boolean updateLiveBadgeMargins(FrameLayout.LayoutParams params, WindowInsets insets) {
        if (insets == null) return false;
        var safe = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
        int topInset = Math.max(0, safe.top - g.dp(10));
        int rightInset = Math.max(0, safe.right - g.dp(10));
        if (params.topMargin == topInset && params.rightMargin == rightInset) return false;
        params.topMargin = topInset;
        params.rightMargin = rightInset;
        return true;
    }

    // 复用同一个实况按钮，切换工具栏时保留按住播放和松手停止的行为。
    private void positionLiveBadge() {
        if (liveBadge == null || liveBadge.getVisibility() != View.VISIBLE) return;
        if (dark && liveBadge.getParent() == top) {
            top.removeView(liveBadge);
            // 可见圆底缩至 24dp，外层仍保留 48dp 的按压区域。
            liveBadge.setBackground(new android.graphics.drawable.InsetDrawable(
                    g.shape(0x80000000, 12), g.dp(12)));
            g.pad(liveBadge, 17, 17);
            g.tint(liveBadge, Color.WHITE);
            var params = new FrameLayout.LayoutParams(g.dp(48), g.dp(48), TOP | RIGHT);
            updateLiveBadgeMargins(params, layer.getRootWindowInsets());
            liveBadge.setOnApplyWindowInsetsListener((view, insets) -> {
                if (updateLiveBadgeMargins(params, insets)) view.setLayoutParams(params);
                return insets;
            });
            layer.addView(liveBadge, params);
            liveBadge.requestApplyInsets();
        } else if (!dark && liveBadge.getParent() == layer) {
            liveBadge.setOnApplyWindowInsetsListener(null);
            layer.removeView(liveBadge);
            liveBadge.setBackground(null);
            g.pad(liveBadge, 12, 12);
            if (AppTheme.dark) g.tint(liveBadge, Screen.INK);
            else liveBadge.setImageTintList(null);
            top.addView(liveBadge, top.getChildCount() - 1,
                    new LinearLayout.LayoutParams(g.dp(48), g.dp(48)));
        }
    }

    // 同类照片翻页时保留整个工具栏，避免反复测量图标和自动字号。
    private void updateBars(Media old) {
        if (old == null || old.video() || m.video() || old.trash != m.trash
                || (old.vault == null) != (m.vault == null)
                || (old.remote == null) != (m.remote == null) || liveBadge.getParent() != top) {
            buildBars();
            return;
        }
        liveBadge.setVisibility(View.GONE);
        top.getChildAt(1).setVisibility(View.GONE);
        filename.setText(m.name);
        counter.setText((index + 1) + " / " + g.photos.size());
        updateFavorite();
    }

    private void buildBars() {
        if (liveBadge != null && liveBadge.getParent() == layer) layer.removeView(liveBadge);
        if (top != null) {
            layer.removeView(top);
            layer.removeView(controls);
        }
        top = stage.bar(true);
        g.pad(top, Screen.GUTTER - 8, 0);
        top.addView(g.button(R.drawable.ic_back, tr(R.string.ui_navigate_back), transition::back), g.dp(48), g.dp(48));
        // 视频小窗入口与右侧信息键对称，受保护的视频只保留等宽空位。
        floatingButton = null;
        if (m.video() && m.vault == null) {
            floatingButton = g.button(R.drawable.ic_floating, tr(R.string.ui_floating_player), floating::request);
            floatingButton.setEnabled(false);
            top.addView(floatingButton, g.dp(48), g.dp(48));
        } else {
            View balance = new View(g);
            balance.setVisibility(m.video() ? View.VISIBLE : View.GONE);
            top.addView(balance, g.dp(48), 1);
        }
        LinearLayout heading = g.box(true);
        heading.setGravity(CENTER);
        filename = g.label(m.name, Screen.BODY, true);
        filename.setSingleLine();
        filename.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        filename.setGravity(CENTER);
        heading.addView(filename, -1, -2);
        var count = g.label((index + 1) + " / " + g.photos.size(), Screen.CAPTION, false);
        count.setTextColor(Screen.MUTED);
        count.setPadding(0, g.dp(2), 0, 0);
        count.setFontFeatureSettings("tnum");
        count.setGravity(CENTER);
        heading.addView(count, -2, -2);
        counter = count;
        g.flex(top, heading);
        liveBadge = g.button(R.drawable.ic_live, tr(R.string.ui_loop_motion_photo), () -> {
            if (motion == null) live(true);
            else endLive();
        });
        liveBadge.setHapticFeedbackEnabled(false);
        liveBadge.setOnLongClickListener(
                v -> {
                    live(false);
                    return true;
                });
        liveBadge.setOnTouchListener(
                (v, e) -> {
                    if (e.getActionMasked() == MotionEvent.ACTION_UP
                            || e.getActionMasked() == MotionEvent.ACTION_CANCEL) endHeldLive();
                    return false;
                });
        liveBadge.setVisibility(View.GONE);
        top.addView(liveBadge, g.dp(48), g.dp(48));
        if (m.video())
            top.addView(g.button(R.drawable.ic_info, tr(R.string.ui_info), this::showInfo), g.dp(48), g.dp(48));
        top.addView(g.button(R.drawable.ic_more, tr(R.string.ui_more), this::more), g.dp(48), g.dp(48));
        layer.addView(top, new FrameLayout.LayoutParams(-1, g.dp(Screen.PAGE_HEADER), TOP));
        controls = stage.bar(false);
        controls.setGravity(CENTER);

        layer.addView(controls, new FrameLayout.LayoutParams(-1, controlHeight(), BOTTOM));
        shortcuts = null;
        favorite = null;
        if (m.video()) {
            resizeControls();
            updateFavorite();
            return;
        }
        shortcuts = g.box(false);
        if (m.vault != null) {
            shortcut(R.drawable.ic_restore, tr(R.string.ui_decrypt_selection), 9);
            g.iconAction(shortcuts, R.drawable.ic_info, tr(R.string.ui_info), this::showInfo);
            g.tint(shortcut(R.drawable.ic_trash, tr(R.string.ui_delete_permanently), 7), Screen.DANGER);
            attachShortcuts();
            return;
        }
        boolean local = m.remote == null && !m.trash;
        if (m.remote != null && !m.trash && g.security.enabled())
            shortcut(R.drawable.ic_lock, tr(R.string.ui_encrypt_selection), 9);
        if (m.trash) shortcut(R.drawable.ic_restore, tr(R.string.ui_restore), 6);
        else shortcut(R.drawable.ic_share, tr(R.string.ui_share), 0);
        if (local) {
            favorite = shortcut(R.drawable.ic_heart, tr(R.string.ui_favorite), 4);
        }
        if (!m.trash) g.iconAction(shortcuts, R.drawable.ic_edit, tr(R.string.ui_edit), this::editPhoto);
        g.iconAction(shortcuts, R.drawable.ic_info, tr(R.string.ui_info), this::showInfo);
        var remove = shortcut(R.drawable.ic_trash, m.trash ? tr(R.string.ui_delete_permanently) : tr(R.string.ui_delete), m.trash ? 7 : 5);
        if (!local) g.tint(remove, Screen.DANGER);
        attachShortcuts();
        updateFavorite();
    }

    // 按胶囊高度重新居中图标，保留各按钮的整格点击范围。
    private void attachShortcuts() {
        int height = g.dp(CONTROL_HEIGHT);
        for (int i = 0; i < shortcuts.getChildCount(); i++) {
            g.sizeActionIcon(shortcuts.getChildAt(i), height);
        }
        controls.addView(shortcuts, -1, height);
        resizeControls();
    }

    // 快捷入口与更多菜单共用同一套系统确认和结果处理。
    private ImageView shortcut(int icon, String name, int action) {
        return g.iconAction(
                shortcuts,
                icon,
                name,
                () -> {
                    if (g.viewer != this) return;
                    pause();
                    new Actions(g, m).perform(action);
                });
    }

    void updateFavorite() {
        if (favorite != null) {
            g.bindFavorite(favorite, m.favorite);
        }
        if (counter == null) return;
        counter.setStateDescription(m.favorite ? tr(R.string.ui_favorited) : null);
    }

    boolean animatedPhoto() {
        return animation != null && animation.animated();
    }

    private void editPhoto() {
        if (editor != null || transition.busy() || g.viewer != this) return;
        if (animation != null && animation.waitForProbe(this::editPhoto)) return;
        if (MediaFormats.previewOnly(m) || animatedPhoto()
                || (image.getDrawable() instanceof android.graphics.drawable.Animatable
                    && ("image/png".equals(m.mime) || "image/avif".equals(m.mime)))) {
            g.toast(tr(R.string.ui_editing_unavailable_for_this_format));
            return;
        }
        if (m.uri == null) {
            g.toast(tr(R.string.ui_original_loading_try_again_later));
            return;
        }
        gestures.cancel();
        editor = new PhotoEditor(this);
        editor.open();
    }

    private void more() {
        if (m.uri == null && m.remote == null) {
            g.toast(tr(R.string.ui_load_media_first));
            return;
        }
        if (!m.video()) pause();
        new Actions(g, m).menu();
    }

    void showInfo() {
        if (info != null || (m.uri == null && !m.video())) return;
        if (!m.video()) pause();
        var dialog = g.sheet();
        info = dialog;
        dialog.setOnDismissListener(closed -> {
            if (info == dialog) info = null;
        });
        var body = g.sheetBody(dialog, tr(R.string.ui_info));
        new Actions(g, m).details(body, this);
        g.showScrollable(dialog, body);
    }

    boolean dismissInfo() {
        if (info == null) return false;
        info.dismiss();
        return true;
    }

    void endHeldLive() {
        if (motion != null && !motion.looping) endLive();
    }

    void live(boolean looping) {
        if (!m.live() || motion != null || info != null || g.viewer != this) return;
        if (!looping) g.taps.hold(layer);
        hdr.reset(g);
        motion = new Motion(this, looping);
        liveBadge.setContentDescription(looping ? tr(R.string.ui_stop_motion_playback) : tr(R.string.ui_release_to_stop));
        g.icon(liveBadge, R.drawable.ic_playing);
        motion.start();
    }

    void endLive() {
        if (motion == null) return;
        Motion current = motion;
        motion = null;
        current.release();
        updatePhotoHdr();
        liveBadge.setContentDescription(tr(R.string.ui_loop_motion_photo));
        g.icon(liveBadge, R.drawable.ic_live);
    }

    private ImageView neighbor(int i) {
        if (i < 0 || i >= g.photos.size()) return null;
        Media item = g.photos.get(i);
        ImageView view = originals.takePreview(item);
        if (view == null) view = new ImageView(g);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        stage.addView(view);
        // 当前页加载期间只读已有预览，视频邻页始终不启动解码器。
        if (view.getDrawable() == null) MediaLoad.preview(g, item, view);
        return view;
    }

    void pauseNeighbors() {
        zoomPhoto.clear();
        if (animation != null) animation.pause();
        if (image != null && image.getDrawable() instanceof android.graphics.drawable.AnimatedImageDrawable animation)
            animation.stop();
        originals.trim();
        MediaLoad.cancelNeighbor(previous);
        MediaLoad.cancelNeighbor(next);
        // 后台或低内存时只保留正在显示的照片，系统解码的邻图也要解除引用。
        for (ImageView view : new ImageView[] {previous, next}) {
            if (view == null || canvas.getTranslationX() != 0) continue;
            Glide.with(g).clear(view);
            view.setImageDrawable(null);
            view.setTag(null);
        }
    }

    void updatePhotoHdr() {
        if (!transition.revealing() && g.viewer == this && editor == null && motion == null && image != null
                && m != null && !m.video() && g.foreground()) hdr.show(this, image.getDrawable(), hdrBase);
    }

    void resumeNeighbors() {
        if (m == null || m.video() || image == null || image.getDrawable() == null
                || editor != null || !g.foreground() || g.viewer != this) return;
        updatePhotoHdr();
        if (image.getDrawable() instanceof android.graphics.drawable.AnimatedImageDrawable animation
                && !animation.isRunning()) animation.start();
        if (animation != null) animation.resume();
        gestures.photoLoaded();
        originals.ready();
        if (previous != null) loadNeighbor(previous, g.photos.get(index - 1));
        if (next != null) loadNeighbor(next, g.photos.get(index + 1));
    }

    void refreshNeighbor(Media item) {
        if (g.viewer != this) return;
        if (previous != null && g.photos.get(index - 1) == item)
            loadNeighbor(previous, item);
        if (next != null && g.photos.get(index + 1) == item)
            loadNeighbor(next, item);
    }

    private void loadNeighbor(ImageView view, Media item) {
        if (item.uri == null && view.getDrawable() == null) MediaLoad.preview(g, item, view);
        if (!m.video() && !item.video() && g.foreground() && item.uri != null) {
            if (MediaLoad.ready(g, item, view)) return;
            if ((item.remote != null && !"image/webp".equals(item.mime)) || "image/jpeg".equals(item.mime)
                    || "image/bmp".equals(item.mime)) MediaLoad.neighbor(g, item, view);
            else if (view.getTag() != originals) MediaLoad.smallPhoto(g, item).into(view);
        }
    }

    void offset(float dx) {
        int span = stage.getWidth() + g.dp(10);
        if (!transition.revealing())
            hdr.departure(g, Math.abs(dx) / Math.max(1f, span * .8f));
        canvas.setTranslationX(dx);
        if (previous != null) previous.setTranslationX(dx - span);
        if (next != null) next.setTranslationX(dx + span);
    }

    void turn(int step) {
        ImageView incoming = step > 0 ? next : previous;
        if (incoming == null) {
            offset(0);
            return;
        }
        if (step > 0) next = null;
        else previous = null;
        index += step;
        show(incoming);
    }

    void movieError(View view) {
        if (view != video) return;
        if (playback != null && player != null) {
            autoStart = playback.playing();
            try {
                resumeTime = Math.max(0, player.getCurrentPosition());
            } catch (IllegalStateException unavailable) {
                // 系统播放器进入错误状态后可能无法再查询进度。
            }
        }
        stopMovie();
        // 每个后端最多尝试一次，避免坏文件在播放器之间反复切换。
        if (!triedMedia3 || (!triedSystem && m.uri != null && floating.active()) || !triedVlc) {
            movie(!triedMedia3 ? null : m.uri, false);
            return;
        }
        if (g.floatingViewer == this) {
            stop();
            g.toast(tr(R.string.ui_video_playback_failed));
            return;
        }
        floating.remove();
        resumeTime = 0;
        state.setText(tr(R.string.ui_video_playback_failed_ntap_to_retry));
        state.setVisibility(View.VISIBLE);
    }

    // Media3 可以直接切换输出窗口。其他播放器在原表面销毁后需按进度重建。
    void switchWindow(int time, boolean play) {
        if (video instanceof Media3Video && playback != null) {
            ((ViewGroup) video.getParent()).removeView(video);
            videoHost().addView(video, 0, new FrameLayout.LayoutParams(-1, -1, CENTER));
            playback.bindWindow();
            loading.position();
            if (playback.playing() != play) playback.toggle();
            playback.reflect();
            return;
        }
        stopMovie();
        resumeTime = time;
        autoStart = play;
        movie(m.uri, true);
    }

    private FrameLayout videoHost() {
        return floating.active() ? floating.window : mediaLayer;
    }

    private boolean triedVlc, triedSystem, triedMedia3;

    private void movie(Uri uri, boolean initial) {
        if (initial) triedVlc = triedSystem = triedMedia3 = false;
        openingVideo = true;
        if (videoServer != null && m.uri == null) g.net.previews.videoStarting(this, true);
        if (startup != null) startup.preparing();
        videoBar = new Playback(this);
        loading.waitFor(0);
        if ((initial && MediaFormats.mpeg(m.name, m.mime))
                || (!triedVlc && triedMedia3 && (triedSystem || uri == null))) {
            triedVlc = true;
            var mpg = new MpgVideo(this);
            video = mpg;
            videoHost().addView(mpg, 0, new FrameLayout.LayoutParams(-1, -1, CENTER));
            mpg.prepare();
            return;
        }
        // 悬浮窗优先使用可随圆角裁剪的纹理表面，本机解码不支持时再用系统播放器。
        if (uri == null || initial && floating.active()) {
            triedMedia3 = true;
            var remote = new Media3Video(this);
            video = remote;
            videoHost().addView(video, 0,
                    new FrameLayout.LayoutParams(-1, -1, CENTER));
            watchTexture(remote);
            remote.prepare();
            return;
        }
        triedSystem = true;
        VideoView view = new VideoView(g);
        video = view;
        videoHost().addView(
                view, 0, new FrameLayout.LayoutParams(-1, -1, CENTER));
        view.setOnErrorListener(
                (p, a, b) -> {
                    movieError(view);
                    return true;
                });
        view.setOnInfoListener((p, what, extra) -> {
            if (view == video && what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_NOT_PLAYING) {
                view.post(() -> movieError(view));
                return true;
            }
            if (view == video && what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START)
                videoFrame(view);
            return false;
        });
        view.setOnPreparedListener(p -> prepared(view, new VideoControl.Local(p)));
        view.setOnCompletionListener(
                p -> {
                    if (view == video && playback != null) playback.complete();
                });
        view.setVideoURI(uri);
    }

    // 只在首次准备完成后消费自动播放意图。切页、暂停和退出后忽略旧回调。
    void prepared(View view, VideoControl prepared) {
        if (view != video || !ownsPlayback()) return;
        videoLoading(false);
        if (startup != null) startup.ready();
        player = prepared;
        if (floating.active()) floating.updateAspect(prepared.displayAspect());
        volume();
        if (videoBar == null) videoBar = new Playback(this);
        else if (playback != null) {
            playback.release();
            videoBar = new Playback(this);
            loading.position();
        }
        boolean start = autoStart && info == null;
        playback = videoBar;
        playback.attach(view, prepared, start);
        // 暂停打开时部分解码器需用户点播放后才提交首帧。
        if (!start) loading.clear();
        if (resumeTime > 0) playback.restorePosition(resumeTime);
        resumeTime = 0;
        if (start) playback.toggle();
        autoStart = false;
    }

    void volume() {
        float v = muted ? 0 : 1;
        if (player != null) player.volume(v);
    }
}
