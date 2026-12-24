package io.todu.spicture;

import android.animation.*;
import android.view.*;
import android.view.animation.DecelerateInterpolator;

/** 单次触摸只选择一种操作。双指离开后的剩余手指不会触发翻页。 */
final class PhotoGestures extends GestureDetector.SimpleOnGestureListener
        implements View.OnTouchListener {
    private final Viewer viewer;
    private final GestureDetector detector;
    private float startSpan, startZoom;
    private boolean scaling;
    private final int slop;
    private final android.os.Handler taps =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private long lastUp;
    private float lastX, lastY;
    private boolean waiting, second, movieTap;
    private final int doubleSlop;
    private final Runnable single = () -> confirmMovieTap();
    private float zoom = 1, downX, downY;
    private boolean seeking;
    private int downSide, lastSide;
    private Playback swipePlayer;
    private boolean ignoreTouch, dismissing, multiple, paging, panning, held;
    private float velocity;
    private ValueAnimator slide, zoomAnimation;

    PhotoGestures(Viewer viewer) {
        this.viewer = viewer;
        detector = new GestureDetector(viewer.g, this);
        doubleSlop = ViewConfiguration.get(viewer.g).getScaledDoubleTapSlop();
        slop = ViewConfiguration.get(viewer.g).getScaledTouchSlop();
    }

    // 按下时固定分区，跨区拖动不切换操作。负值表示左侧，正值表示右侧。
    private int videoSide(float x) {
        int width = viewer.layer.getWidth();
        if (width <= 0) return 0;
        return x * 10 < width * 3 ? -1 : x * 10 >= width * 7 ? 1 : 0;
    }

    @Override
    public boolean onDown(MotionEvent event) {
        return true;
    }

    @Override
    public void onLongPress(MotionEvent e) {
        if (multiple || paging || dismissing || viewer.info != null || viewer.g.viewer != viewer)
            return;
        if (viewer.playback != null && downSide != 0 && !viewer.floating.active()) {
            held = true;
            viewer.playback.beginScan(downSide > 0);
        } else if (!panning && zoom == 1 && viewer.m.live()) {
            held = true;
            viewer.live(false);
        }
    }

    @Override
    public boolean onDoubleTap(MotionEvent e) {
        if (viewer.info != null || multiple) return false;
        if (viewer.m.video()) return false;
        panning = true;
        if (zoomAnimation != null) zoomAnimation.cancel();
        float original = snapZoom();
        float target = zoom == 1 ? 2 : 1;
        // 小图从任意倍率还原到原尺寸，再次双击回到适屏。容差用于消除动画浮点误差。
        if (original > 0 && original < 1)
            target = Math.abs(zoom - original) < original * .0001f ? 1 : original;
        zoomAnimation = ValueAnimator.ofFloat(zoom, target);
        zoomAnimation.setDuration(190);
        zoomAnimation.addUpdateListener(a -> scale((float) a.getAnimatedValue()));
        zoomAnimation.start();
        return true;
    }

    // 鼠标连续点击的间隔可能短于系统双击最小值。视频只限制最长间隔和距离，
    // 第二次抬起且仍是轻触才执行双击操作，拖动、取消和多指操作不会触发。
    private void beginTap(MotionEvent e) {
        movieTap = viewer.m.video() && viewer.info == null;
        downSide = movieTap ? videoSide(e.getX()) : 0;
        detector.setOnDoubleTapListener(movieTap ? null : this);
        second = false;
        if (!waiting) return;
        taps.removeCallbacks(single);
        long gap = e.getEventTime() - lastUp;
        second =
                movieTap
                        && gap >= 0
                        && gap <= ViewConfiguration.getDoubleTapTimeout()
                        && lastSide == downSide
                        && Math.hypot(lastX - e.getX(), lastY - e.getY()) <= doubleSlop;
        waiting = false;
    }

    @Override
    public boolean onSingleTapUp(MotionEvent e) {
        if (!movieTap || viewer.info != null || multiple || held || paging || viewer.g.viewer != viewer)
            return false;
        if (second) {
            second = false;
            // 中间双击只还原缩放和偏移，已适屏时保持原样。
            if (downSide == 0) scale(1f);
            else if (viewer.playback != null) viewer.playback.skip(downSide > 0);
        } else {
            waiting = true;
            lastSide = downSide;
            lastUp = e.getEventTime();
            lastX = e.getX();
            lastY = e.getY();
            taps.postDelayed(single, ViewConfiguration.getDoubleTapTimeout());
        }
        return true;
    }

    private void confirmMovieTap() {
        if (waiting && viewer.g.viewer == viewer && viewer.info == null)
            viewer.layer.performClick();
        waiting = false;
    }

    void cancelTap() {
        taps.removeCallbacks(single);
        waiting = second = movieTap = false;
    }

    @Override
    public boolean onSingleTapConfirmed(MotionEvent e) {
        if (viewer.g.viewer == viewer && !multiple && !held) viewer.layer.performClick();
        return true;
    }

    @Override
    public boolean onScroll(MotionEvent first, MotionEvent now, float dx, float dy) {
        if (multiple || held || viewer.info != null) return false;
        float x = now.getX() - downX, y = now.getY() - downY;
        // 居中铺满时横滑仍可翻页或调整进度，手动放大则保留画面平移。
        if (panning && fillVideo && Math.abs(x) > slop && Math.abs(x) > Math.abs(y) * 1.15f)
            panning = false;
        if (panning) {
            pan(viewer.mediaLayer.getTranslationX() - dx, viewer.mediaLayer.getTranslationY() - dy);
            return true;
        }
        if (!paging && !dismissing && y > slop && y > Math.abs(x) * 1.15f) {
            dismissing = true;
            viewer.alignAlbum();
        }
        if (dismissing) {
            viewer.transition.drag(Math.max(0, y - slop));
            return true;
        }
        if (!paging && Math.abs(x) > slop && Math.abs(x) > Math.abs(y) * 1.15f) {
            paging = true;
            seeking = downSide != 0 && viewer.playback != null
                    && viewer.g.prefs.getBoolean(Playback.SWIPE_SEEK, Playback.DEFAULT_SWIPE_SEEK);
            if (seeking) {
                swipePlayer = viewer.playback;
                if (swipePlayer != null) swipePlayer.beginSwipe();
            }
        }
        if (seeking) {
            if (swipePlayer != null && swipePlayer == viewer.playback)
                swipePlayer.swipe(x / Math.max(1, viewer.layer.getWidth()));
        } else if (paging) {
            if (atEdge(x)) x *= .18f;
            viewer.offset(x);
        }
        return true;
    }

    private void finishSwipe(boolean cancel) {
        if (swipePlayer != null && swipePlayer == viewer.playback) swipePlayer.finishSwipe(cancel);
        swipePlayer = null;
        seeking = false;
    }

    private boolean atEdge(float x) {
        return x > 0 ? viewer.index == 0 : viewer.index + 1 == viewer.g.photos.size();
    }

    @Override
    public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
        velocity = vx;
        return true;
    }

    @Override
    public boolean onTouch(View view, MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) ignoreTouch = slide != null || viewer.transition.busy();
        if (ignoreTouch || slide != null) return true;
        if (action == MotionEvent.ACTION_DOWN) {
            beginTap(event);
            downX = event.getX();
            downY = event.getY();
            multiple = paging = held = false;
            panning = zoom > 1;
            velocity = 0;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (dismissing) viewer.transition.drag(0);
            dismissing = false;
            multiple = true;
            if (held && viewer.playback != null) viewer.playback.endScan();
            viewer.endHeldLive();
            if (zoomAnimation != null) zoomAnimation.cancel();
            if (seeking) finishSwipe(true);
            else if (paging) viewer.offset(0);
            paging = false;
        }
        if (multiple) pinch(event, action);
        detector.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (held && viewer.playback != null) viewer.playback.endScan();
            viewer.endHeldLive();
            boolean cancel = action == MotionEvent.ACTION_CANCEL;
            if (dismissing) {
                dismissing = false;
                viewer.transition.finishDrag(!cancel && event.getY() - downY > viewer.g.dp(52));
            } else if (seeking) finishSwipe(cancel);
            else if (paging) settle(cancel);
            else if (!cancel && !multiple && !panning && !held) {
                float dy = event.getY() - downY;
                if (Math.abs(dy) > viewer.g.dp(52)
                        && Math.abs(dy) > Math.abs(event.getX() - downX)) {
                    if (dy < 0) viewer.showInfo();
                    else if (!viewer.dismissInfo()) viewer.transition.finishDrag(true);
                }
            }
        }
        return true;
    }

    // 系统缩放检测会在双指间距小于设备阈值时提前结束。以起始距离为基准，
    // 保留收拢的最后一段，第三指加入或离开后重新取基准，避免画面跳动。
    private void pinch(MotionEvent event, int action) {
        if (viewer.info != null) return;
        if (event.getPointerCount() != 2 || action == MotionEvent.ACTION_POINTER_DOWN) {
            startSpan = 0;
            scaling = false;
            if (event.getPointerCount() != 2) return;
        }
        float span =
                (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
        if (action == MotionEvent.ACTION_CANCEL) return;
        if (startSpan == 0) {
            if (span < slop * 2f) return;
            startSpan = span;
            startZoom = zoom;
            return;
        }
        if (!scaling && Math.abs(span - startSpan) <= slop) return;
        scaling = true;
        float requested = startZoom * span / startSpan;
        float target = snapZoom();
        // 进入吸附区后扩大退出阈值，手指在临界点轻微抖动不会反复振动。
        if (target > 0) {
            boolean crossed = (zoom - target) * (requested - target) < 0;
            if (crossed || Math.abs(requested - target) <= target * (zoom == target ? .09f : .045f)) {
                if (zoom != target) viewer.g.taps.snap(viewer.layer);
                requested = target;
                if (crossed && span > 0) {
                    startSpan = span;
                    startZoom = target;
                }
            }
        }
        // 让特别小或大的图片也能缩放到原尺寸，并留出脱离吸附的空间。
        float min = target > 0 ? Math.min(.25f, target * .8f) : .25f;
        float max = Math.max(5, target * 1.2f);
        scale(Math.max(min, Math.min(max, requested)));
    }

    // 以实际绘制的长边计算 1:1 比例，横竖旋转或解码降采样不会改变原图长边。
    private float snapZoom() {
        if (viewer.m.video()) return 1;
        var image = viewer.image;
        int edge = viewer.m.sourceEdge;
        if (edge <= 0 || image == null || image.getDrawable() == null) return 0;
        bounds.set(image.getDrawable().getBounds());
        image.getImageMatrix().mapRect(bounds);
        float displayed = Math.max(bounds.width(), bounds.height());
        return displayed > 0 ? edge / displayed : 0;
    }

    private void settle(boolean cancel) {
        float x = viewer.canvas.getTranslationX();
        int width = viewer.stage.getWidth();
        boolean fling = Math.abs(velocity) > viewer.g.dp(550) && velocity * x > 0;
        int step =
                !cancel && !atEdge(x) && (Math.abs(x) > width * .23f || fling)
                        ? (x < 0 ? 1 : -1)
                        : 0;
        float end = -step * (width + viewer.g.dp(10));
        slide = ValueAnimator.ofFloat(x, end);
        slide.setDuration(180);
        slide.setInterpolator(new DecelerateInterpolator());
        slide.addUpdateListener(a -> viewer.offset((float) a.getAnimatedValue()));
        slide.addListener(
                new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator a) {
                        slide = null;
                        if (step != 0 && viewer.g.viewer == viewer) viewer.turn(step);
                    }
                });
        slide.start();
    }

    void clampPan() {
        pan(viewer.mediaLayer.getTranslationX(), viewer.mediaLayer.getTranslationY());
    }

    private final android.graphics.RectF bounds = new android.graphics.RectF();

    private void pan(float x, float y) {
        var layer = viewer.mediaLayer;
        float width = 0, height = 0;
        if (zoom > 1 && viewer.video != null) {
            width = viewer.video.getWidth();
            height = viewer.video.getHeight();
        } else if (zoom > 1 && viewer.image != null && viewer.image.getDrawable() != null) {
            bounds.set(viewer.image.getDrawable().getBounds());
            viewer.image.getImageMatrix().mapRect(bounds);
            width = bounds.width();
            height = bounds.height();
        }
        float maxX = Math.max(0, (width * zoom - layer.getWidth()) / 2);
        float maxY = Math.max(0, (height * zoom - layer.getHeight()) / 2);
        layer.setTranslationX(Math.max(-maxX, Math.min(maxX, x)));
        layer.setTranslationY(Math.max(-maxY, Math.min(maxY, y)));
        viewer.zoomPhoto.update(zoom);
    }

    private boolean fillVideo;

    void toggleVideoFill() {
        if (viewer.video == null || viewer.floating.active()) return;
        boolean fill = zoom == 1 && !fillVideo;
        reset();
        fillVideo = fill;
        videoLayout();
    }

    // 视频本身已按比例适配容器。折叠、旋转或隐藏工具栏后按新的可用面积重算。
    void videoLayout() {
        var video = viewer.video;
        if (!fillVideo || video == null || viewer.floating.active()) {
            clampPan();
            return;
        }
        var layer = viewer.mediaLayer;
        if (video.getWidth() <= 0 || video.getHeight() <= 0
                || layer.getWidth() <= 0 || layer.getHeight() <= 0) return;
        layer.setTranslationX(0);
        layer.setTranslationY(0);
        applyScale(Math.max((float) layer.getWidth() / video.getWidth(),
                (float) layer.getHeight() / video.getHeight()));
    }

    private void scale(float value) {
        fillVideo = false;
        applyScale(value);
    }

    private void applyScale(float value) {
        zoom = value;
        if (viewer.playback != null) viewer.playback.zoomState(fillVideo || zoom != 1);
        viewer.mediaLayer.setScaleX(zoom);
        viewer.mediaLayer.setScaleY(zoom);
        clampPan();
    }

    // 双指操作可能早于首张适屏图解码完成。
    void photoLoaded() {
        viewer.zoomPhoto.update(zoom);
    }

    void reset() {
        if (seeking) finishSwipe(true);
        dismissing = false;
        cancelTap();
        if (zoomAnimation != null) zoomAnimation.cancel();
        zoom = 1;
        scale(1);
    }

    // 退出时冻结正在翻动的页面，避免翻页回调重建查看器并取消退出动画。
    void stopPaging() {
        if (slide != null) {
            slide.removeAllListeners();
            slide.cancel();
            slide = null;
        }
    }

    void cancel() {
        stopPaging();
        reset();
    }
}
