package io.todu.spicture;

import android.animation.ValueAnimator;
import android.view.View;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;

/** 预览阶段只更新视图，提交后仍由原来的返回入口决定退出哪一层。 */
@androidx.annotation.RequiresApi(34)
final class BackMotion implements OnBackAnimationCallback {
    private final Gallery gallery;
    private ViewerTransition photo;
    private View page;

    BackMotion(Gallery gallery) {
        this.gallery = gallery;
    }

    @Override public void onBackStarted(BackEvent event) {
        reset();
        if (!ValueAnimator.areAnimatorsEnabled() || gallery.selection.active || gallery.net.active) return;
        if (gallery.viewer != null) {
            var transition = gallery.viewer.transition;
            if (transition.beginBack()) photo = transition;
        } else {
            page = gallery.backPage();
            if (page == null) return;
            page.animate().cancel();
            page.setTranslationX(0);
        }
        onBackProgressed(event);
    }

    @Override public void onBackProgressed(BackEvent event) {
        float p = event.getProgress();
        if (photo != null) photo.previewBack(p);
        if (page == null || !page.isAttachedToWindow()) return;
        page.setTranslationY(PageMotion.distance(gallery) * p);
        page.setAlpha(1 - p);
    }

    @Override public void onBackCancelled() {
        if (photo != null) photo.restoreBack();
        photo = null;
        if (page != null) PageMotion.settle(page, 145);
        page = null;
    }

    @Override public void onBackInvoked() {
        photo = null;
        reset();
        gallery.onBackPressed();
    }

    void reset() {
        if (photo != null) photo.cancel();
        photo = null;
        if (page == null) return;
        page.animate().cancel();
        page.setTranslationX(0);
        page.setTranslationY(0);
        page.setAlpha(1);
        page = null;
    }
}
