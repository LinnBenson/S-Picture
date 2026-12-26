package io.todu.spicture;

import android.animation.ValueAnimator;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** 页面只做短距离位移和淡化，不依赖封面位置、图片比例或列表滚动状态。 */
final class PageMotion {
    static final DecelerateInterpolator EASE = new DecelerateInterpolator(1.45f);

    static int duration(Gallery g) {
        return g.wide() ? 175 : 205;
    }

    static int distance(Gallery g) {
        return g.dp(g.wide() ? 14 : 20);
    }

    static void page(Gallery g, View view, boolean returning) {
        slide(g, view, returning ? -1 : 1, true, false);
    }

    // 同级导航按选项顺序移动，工具选项只动画局部区域。
    static void slide(Gallery g, View view, int direction, boolean vertical, boolean compact) {
        if (direction == 0 || !ValueAnimator.areAnimatorsEnabled()) return;
        int sign = Integer.signum(direction);
        if (!vertical && g.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) sign = -sign;
        int offset = (compact ? g.dp(12) : distance(g)) * sign;
        view.animate().cancel();
        view.setTranslationX(vertical ? 0 : offset);
        view.setTranslationY(vertical ? offset : 0);
        view.setAlpha(compact ? .45f : 0f);
        settle(view, compact ? 155 : duration(g));
    }

    // 目录异步加载可能替换正在入场的页面，沿用当前透明度和位移。
    static void resume(Gallery g, View view, View previous) {
        if (previous == null || previous.getAlpha() >= 1 || !ValueAnimator.areAnimatorsEnabled()) return;
        previous.animate().cancel();
        view.setAlpha(previous.getAlpha());
        view.setTranslationY(previous.getTranslationY());
        view.setTranslationX(previous.getTranslationX());
        settle(view, Math.max(1, Math.round(duration(g) * (1 - view.getAlpha()))));
    }

    static void settle(View view, int duration) {
        // 正文位移不会自动重录根容器绘制的手势区，最后一帧也要同步。
        if (view.getContext() instanceof Gallery g && view.getParent() instanceof FrostedShell)
            view.animate().setUpdateListener(frame -> g.root.invalidate());
        view.animate().translationX(0).translationY(0).alpha(1).setDuration(duration)
                .setInterpolator(EASE).start();
    }
}
