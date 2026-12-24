package io.todu.spicture;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;

/** 只变换外层舞台，保留媒体自身的缩放、平移和翻页位置。 */
final class ViewerTransition {
    private final Viewer viewer;
    private ValueAnimator animation;
    private boolean exiting, revealing, predicting;
    private boolean moving, returningFromEditor;
    private float travelY;
    private float progress, gestureStart;

    ViewerTransition(Viewer viewer) {
        this.viewer = viewer;
    }

    boolean revealing() {
        return revealing;
    }

    boolean busy() {
        return animation != null || predicting;
    }

    void enter() {
        if (viewer.m.video() || !ValueAnimator.areAnimatorsEnabled()) return;
        travelY = PageMotion.distance(viewer.g);
        moving = true;
        frame(1);
        travel(0);
    }

    // 编辑页下方仍是查看页，保持整层背景不透明，只让画面和工具栏入场。
    void returnFromEditor() {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        returningFromEditor = true;
        editorFrame(1f);
        animate(PageMotion.duration(viewer.g), a -> editorFrame(1f - a.getAnimatedFraction()));
    }

    private void editorFrame(float remaining) {
        viewer.stage.setTranslationY(-PageMotion.distance(viewer.g) * remaining);
        viewer.stage.setAlpha(viewer.hdr.active() ? 1f : 1f - remaining);
        viewer.top.setAlpha(viewer.dark ? 0f : 1f - remaining);
        viewer.controls.setAlpha(viewer.dark ? 0f : 1f - remaining);
        if (remaining == 0f) returningFromEditor = false;
    }

    // 进出和侧滑共用同一进度，翻页、缩放和屏幕尺寸都不影响退出位置。
    private void frame(float fraction) {
        progress = fraction;
        viewer.layer.setTranslationY(travelY * fraction);
        reveal(fraction);
    }

    private void travel(float end) {
        float start = progress;
        exiting = end == 1;
        int duration = Math.round(PageMotion.duration(viewer.g) * Math.abs(end - start));
        animate(Math.max(1, duration), a -> frame(start + (end - start) * a.getAnimatedFraction()));
    }

    boolean handleDown() {
        if (exiting || predicting) return true;
        if (moving || returningFromEditor) cancel();
        return false;
    }

    boolean beginBack() {
        if (returningFromEditor) cancel();
        if (exiting || viewer.m.video() || viewer.motion != null || viewer.info != null
                || viewer.editor != null || !ValueAnimator.areAnimatorsEnabled()) return false;
        if (!moving && (busy() || revealing)) return false;
        stopAnimation();
        if (!moving) travelY = PageMotion.distance(viewer.g);
        moving = true;
        gestureStart = progress;
        predicting = true;
        return true;
    }

    void previewBack(float fraction) {
        if (predicting) frame(gestureStart + (1 - gestureStart) * fraction);
    }

    void restoreBack() {
        if (!predicting) return;
        predicting = false;
        travel(0);
    }

    // 两个栏共用同一进度，途中反向切换时从当前位置继续。
    void toggle() {
        if (exiting || predicting || viewer.stage.getTranslationY() > 0) return;
        if (moving) cancel();
        float start = viewer.controls.getAlpha();
        cancel();
        viewer.dark = !viewer.dark;
        viewer.style(true);
        viewer.top.setVisibility(View.VISIBLE);
        viewer.controls.setVisibility(View.VISIBLE);
        float end = viewer.dark ? 0f : 1f;
        bars(start);
        int duration = viewer.m.video() ? (viewer.dark ? 150 : 185) : 230;
        animate(Math.max(1, Math.round(duration * Math.abs(end - start))), a -> {
            float fraction = a.getAnimatedFraction();
            float alpha = start + (end - start) * fraction;
            bars(alpha);
            if (fraction == 1f && viewer.dark) {
                viewer.top.setVisibility(View.INVISIBLE);
                viewer.controls.setVisibility(View.INVISIBLE);
                viewer.g.immersiveMedia(true);
            }
        });
    }

    private void bars(float shown) {
        viewer.fadeBackground(shown);
        // 视频控件只移动一小段，避免横屏和手势区高度改变时整条面板滑出。
        boolean video = viewer.m.video();
        viewer.top.setTranslationY((shown - 1) * (video ? viewer.g.dp(8) : viewer.top.getHeight()));
        viewer.controls.setTranslationY((1 - shown) * (video ? viewer.g.dp(12) : viewer.controls.getHeight()));
        viewer.top.setAlpha(shown);
        viewer.controls.setAlpha(shown);
    }

    void drag(float distance) {
        viewer.stage.setTranslationY(distance);
        reveal(Math.min(1, distance / Math.max(1, viewer.layer.getHeight())));
    }

    // 先让相册恢复自己的背景和导航栏底色，以免移除查看层时底色再跳一次。
    private void reveal(float fraction) {
        if (fraction > 0 && !revealing) {
            revealing = true;
            viewer.g.root.setBackgroundColor(Screen.BG);
            viewer.g.navigationSurface();
        }
        if (!revealing) return;
        viewer.hdr.departure(viewer.g, fraction / .4f);
        if (viewer.hdr.active()) {
            // HDR 画面不参与整屏半透明合成。先降低高光，再淡出已经回到普通亮度的画面。
            viewer.layer.getBackground().setAlpha(Math.round(255 * (1 - fraction)));
            viewer.top.setAlpha(viewer.dark ? 0 : 1 - fraction);
            viewer.controls.setAlpha(viewer.dark ? 0 : 1 - fraction);
            viewer.stage.setAlpha(Math.min(1f, (1 - fraction) / .6f));
            if (viewer.liveBadge != null && viewer.liveBadge.getParent() == viewer.layer)
                viewer.liveBadge.setAlpha(1 - fraction);
        } else viewer.layer.setAlpha(1 - fraction);
        if (fraction == 0) {
            revealing = false;
            viewer.g.root.setBackgroundColor(viewer.dark ? android.graphics.Color.BLACK
                    : viewer.m.video() ? Screen.SURFACE : Screen.BG);
            viewer.g.surfaces(0);
            if (!exiting) viewer.updatePhotoHdr();
        }
    }

    void back() {
        if (exiting) return;
        if (viewer.m.video() || !ValueAnimator.areAnimatorsEnabled()) {
            viewer.close();
            return;
        }
        viewer.gestures.stopPaging();
        viewer.endLive();
        if (!moving) {
            cancel();
            travelY = PageMotion.distance(viewer.g);
        }
        stopAnimation();
        viewer.alignAlbum();
        predicting = false;
        moving = true;
        travel(1);
    }

    void finishDrag(boolean close) {
        exiting = close;
        float start = viewer.stage.getTranslationY();
        if (close) {
            float alpha = Math.min(1, start / Math.max(1, viewer.layer.getHeight()));
            int distance = PageMotion.distance(viewer.g);
            animate(PageMotion.duration(viewer.g), a -> {
                float p = a.getAnimatedFraction();
                viewer.stage.setTranslationY(start + distance * p);
                reveal(alpha + (1 - alpha) * p);
            });
        } else animate(155, a -> drag(start * (1 - a.getAnimatedFraction())));
    }

    private void animate(int duration, ValueAnimator.AnimatorUpdateListener update) {
        animation = ValueAnimator.ofFloat(0, 1);
        animation.setDuration(duration);
        animation.setInterpolator(PageMotion.EASE);
        animation.addUpdateListener(update);
        animation.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animator) {
                animation = null;
                if (!exiting) moving = false;
                if (exiting && viewer.g.viewer == viewer) viewer.close();
            }
        });
        animation.start();
    }

    private void stopAnimation() {
        if (animation != null) {
            animation.removeAllListeners();
            animation.cancel();
            animation = null;
        }
    }

    void cancel() {
        stopAnimation();
        if (returningFromEditor) editorFrame(0f);
        if (moving || revealing) {
            viewer.layer.setTranslationY(0);
            viewer.stage.setTranslationY(0);
            reveal(0);
        }
        progress = 0;
        moving = predicting = exiting = false;
    }
}
