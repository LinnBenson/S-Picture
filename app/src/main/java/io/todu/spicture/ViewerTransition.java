package io.todu.spicture;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** 只变换外层舞台，保留媒体自身的缩放、平移和翻页位置。 */
final class ViewerTransition {
    private final Viewer viewer;
    private ValueAnimator animation;
    private boolean exiting, revealing;

    ViewerTransition(Viewer viewer) {
        this.viewer = viewer;
    }

    boolean revealing() {
        return revealing;
    }

    boolean busy() {
        return animation != null;
    }

    // 两个栏共用同一进度，途中反向切换时从当前位置继续。
    void toggle() {
        if (exiting || viewer.stage.getTranslationY() > 0) return;
        float start = viewer.controls.getAlpha();
        cancel();
        viewer.dark = !viewer.dark;
        viewer.style(true);
        viewer.top.setVisibility(View.VISIBLE);
        viewer.controls.setVisibility(View.VISIBLE);
        float end = viewer.dark ? 0f : 1f;
        bars(start);
        animate(Math.max(1, Math.round(230 * Math.abs(end - start))), a -> {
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
        viewer.top.setTranslationY((shown - 1) * viewer.top.getHeight());
        viewer.controls.setTranslationY((1 - shown) * viewer.controls.getHeight());
        viewer.top.setAlpha(shown);
        viewer.controls.setAlpha(shown);
    }

    private void transform(float y, float scale) {
        viewer.stage.setTranslationY(y);
        viewer.stage.setScaleX(scale);
        viewer.stage.setScaleY(scale);
    }

    void drag(float distance) {
        float fraction = Math.min(1, distance / Math.max(1, viewer.layer.getHeight()));
        transform(distance, 1 - .25f * fraction);
        reveal(fraction);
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
            viewer.top.setAlpha(1 - fraction);
            viewer.controls.setAlpha(1 - fraction);
            viewer.stage.setAlpha(Math.min(1f, (1 - fraction) / .6f));
            if (viewer.liveBadge != null && viewer.liveBadge.getParent() == viewer.layer)
                viewer.liveBadge.setAlpha(1 - fraction);
        } else viewer.layer.setAlpha(1 - fraction);
        if (fraction == 0) {
            revealing = false;
            viewer.g.root.setBackgroundColor(viewer.dark ? android.graphics.Color.BLACK
                    : viewer.m.video() ? android.graphics.Color.WHITE : Screen.BG);
            viewer.g.surfaces(0, 0);
            viewer.updatePhotoHdr();
        }
    }

    void back() {
        if (exiting) return;
        if (!viewer.hdr.active()) {
            viewer.close();
            return;
        }
        cancel();
        viewer.alignAlbum();
        exiting = true;
        animate(160, a -> reveal(a.getAnimatedFraction()));
    }

    void finishDrag(boolean close) {
        exiting = close;
        float start = viewer.stage.getTranslationY();
        float end = close ? viewer.layer.getHeight() : 0;
        animate(close ? 220 : 170, a -> drag(start + (end - start) * a.getAnimatedFraction()));
    }

    private void animate(int duration, ValueAnimator.AnimatorUpdateListener update) {
        animation = ValueAnimator.ofFloat(0, 1);
        animation.setDuration(duration);
        animation.setInterpolator(new DecelerateInterpolator());
        animation.addUpdateListener(update);
        animation.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animator) {
                animation = null;
                if (exiting && viewer.g.viewer == viewer) viewer.close();
            }
        });
        animation.start();
    }

    void cancel() {
        if (animation != null) {
            animation.removeAllListeners();
            animation.cancel();
            animation = null;
        }
        if (!exiting) drag(0);
        exiting = false;
    }
}
