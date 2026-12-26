package io.todu.spicture;

import android.animation.ValueAnimator;
import android.view.View;
import android.widget.FrameLayout;
import androidx.recyclerview.widget.RecyclerView;

/** 只跟随用户发起的滚动，恢复位置和切换页面时不自动进入全屏。 */
final class FullscreenBrowse extends RecyclerView.OnScrollListener {
    static final String KEY = "fullscreenBrowse";
    private final Gallery g;
    private final FrostedShell shell;
    private final View navigation;
    private final int scrollThreshold;
    private boolean scrolling, hidden;
    private int distance, offset;
    private ValueAnimator animation;

    FullscreenBrowse(Gallery g, FrostedShell shell, View navigation) {
        this.g = g;
        this.shell = shell;
        this.navigation = navigation;
        scrollThreshold = g.dp(Screen.PAGE_HEADER);
        g.grid.addOnScrollListener(this);
    }

    @Override public void onScrollStateChanged(RecyclerView list, int state) {
        if (state == RecyclerView.SCROLL_STATE_SETTLING) return;
        scrolling = state == RecyclerView.SCROLL_STATE_DRAGGING;
        distance = 0;
    }

    @Override public void onScrolled(RecyclerView list, int dx, int dy) {
        if (list != g.grid || g.selection.active || g.viewer != null) return;
        // 索引通过重新布局跳转，回到首屏时不一定有滚动增量。
        if (dy == 0) {
            if ((hidden || offset > 0) && coveredHeight(list) < (hidden ? height() : offset)) reset();
            return;
        }
        // 快速回滚可能比展开动画更早到顶，不能让网格的顶部留白先露出来。
        if (dy < 0 && (hidden || offset > 0)) {
            int limit = coveredHeight(list);
            if (limit < offset || limit == 0) {
                show();
                move(Math.min(offset, limit));
            }
        }
        if (!scrolling || g.search.active()) return;
        if (hidden) {
            distance = Math.min(0, distance + dy);
            if (distance <= -scrollThreshold) show();
        } else {
            distance = Math.max(0, distance + dy);
            if (distance < scrollThreshold) return;
            if (coveredHeight(list) >= height()) animate(true);
        }
    }

    // 首页首项之前还有随列表滚动的搜索框，要等它完全离开屏幕。
    private int coveredHeight(RecyclerView list) {
        var layout = list.getLayoutManager();
        if (layout == null || list.getChildCount() == 0) return 0;
        View first = layout.findViewByPosition(0);
        if (first == null) return height();
        int search = g.search.homeField() ? g.dp(ViewModes.ROW_HEIGHT) : 0;
        return Math.max(0, list.getPaddingTop() - layout.getDecoratedTop(first) - search);
    }

    private int height() {
        return g.root.getPaddingTop() + scrollThreshold;
    }

    boolean isHidden() {
        return hidden;
    }

    boolean show() {
        if (!hidden) return false;
        animate(false);
        return true;
    }

    private void animate(boolean hide) {
        if (animation != null) animation.cancel();
        hidden = hide;
        distance = 0;
        if (hide) setEndPadding(true);
        g.immersiveMedia(hide);
        animation = ValueAnimator.ofInt(offset, hide ? height() : 0);
        animation.setDuration(220);
        animation.addUpdateListener(a -> {
            int next = (int) a.getAnimatedValue();
            move(hide ? next : Math.min(offset, next));
        });
        animation.start();
    }

    // 扩大视口时抵消网格原有的负边距，让照片停在原来的屏幕坐标。
    private void move(int pixels) {
        if (pixels == 0 && !hidden) setEndPadding(false);
        if (offset == pixels) return;
        offset = pixels;
        g.root.setClipToPadding(offset == 0);
        var params = (FrameLayout.LayoutParams) shell.getLayoutParams();
        params.topMargin = -offset;
        float progress = Math.min(1f, (float) offset / height());
        int bottom = g.root.getPaddingBottom();
        if (navigation != null) {
            // 手机导航随正文底边移出。折叠屏的悬浮栏挂在根容器，需单独移动。
            if (navigation.getParent() == shell) {
                if (navigation.getVisibility() == View.VISIBLE) bottom += navigation.getHeight();
            } else {
                navigation.setTranslationY(progress * (g.root.getHeight() - navigation.getTop()));
            }
        }
        params.bottomMargin = -Math.round(bottom * progress);
        // 网格本身尺寸不变，仍需让右侧索引跟随父容器的裁剪边界重绘。
        g.grid.invalidate();
        shell.requestLayout();
        g.root.invalidate();
    }

    private void setEndPadding(boolean full) {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            shell.fullscreen(full);
            return;
        }
        // Android 11 的列表不经过磨砂层布局。
        var list = g.grid;
        int normal = navigation != null && g.wide() ? g.dp(FrostedShell.CLEARANCE) : 0;
        int padding = full ? list.getPaddingLeft() : normal;
        if (list.getPaddingBottom() != padding)
            list.setPadding(list.getPaddingLeft(), list.getPaddingTop(), list.getPaddingRight(), padding);
    }

    void reset() {
        scrolling = false;
        if (animation != null) animation.cancel();
        if (hidden) g.immersiveMedia(false);
        hidden = false;
        move(0);
    }
}
