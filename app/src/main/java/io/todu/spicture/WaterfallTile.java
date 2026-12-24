package io.todu.spicture;

import android.animation.ValueAnimator;
import android.content.Context;
import android.view.Gravity;
import android.widget.FrameLayout;

/** 首次绑定可能早于网格布局，等瀑布流确定列宽后再计算缩略图高度。 */
final class WaterfallTile extends FrameLayout {
    // 布局使用高宽比，横向 4:3 的图标卡片高为列宽的四分之三。
    static final float ICON_RATIO = 3f / 4f;
    // 保留常见 20:9 截图的完整高度，只对列表里的超长照片和封面限高。
    static final float MAX_PHOTO_RATIO = 2.25f;
    private float ratio = 1;
    private float pendingRatio;
    private ValueAnimator resize;
    private int displayedHeight;

    // 分屏按实际内容宽度选列，常规手机保留双列，极窄窗口避免文字和图标重叠。
    static int contentWidth(int width) {
        return width - 2 * (Screen.GUTTER - Tiles.TILE_INSET);
    }

    static int columns(int available, boolean foldableLandscape) {
        if (available < 252) return 1;
        if (available < 492) return 2;
        if (available < 688) return 3;
        // 横向大屏折叠设备保留四列。
        if (foldableLandscape || available < 1024) return 4;
        if (available < 1120) return 5;
        if (available < 1232) return 6;
        return Math.max(7, available / 164);
    }

    WaterfallTile(Context context) {
        super(context);
        setClipChildren(false);
    }

    static float mediaRatio(Media media) {
        float next = media.width > 0 && media.height > 0 ? (float) media.height / media.width : media.previewRatio;
        if (media.remote != null && !media.ratioKnown && media.width <= 0 && next == 1f)
            next = ICON_RATIO;
        return media.video() ? next : Math.min(next, MAX_PHOTO_RATIO);
    }

    void bind(Media media) {
        setRatio(mediaRatio(media));
    }

    // 解码结果先留在对应卡片，重新绑定时丢弃旧请求留下的待更新尺寸。
    boolean deferRatio(float next) {
        pendingRatio = next == ratio ? 0 : next;
        return pendingRatio > 0;
    }

    boolean hasPendingRatio() {
        return pendingRatio > 0;
    }

    void applyPendingRatio() {
        if (hasPendingRatio()) setRatio(pendingRatio);
    }

    void bindCoverRatio(float next) {
        setRatio(Math.min(next, MAX_PHOTO_RATIO));
    }

    private void setRatio(float next) {
        pendingRatio = 0;
        if (!Float.isFinite(next) || next <= 0) next = 1;
        if (ratio == next) return;
        ratio = next;
        requestLayout();
    }

    // 列表一次排到最终位置，只有卡片内部按当前高度布局。图片由 ImageView 等比居中，
    // 底部文字和圆角也保持原尺寸；每帧不向瀑布流发起重新排版。
    void animateHeight(int from, int to, long duration) {
        if (resize != null && resize.isRunning()) from = displayedHeight;
        finishResize();
        if (from <= 0 || to <= 0 || from == to || !ValueAnimator.areAnimatorsEnabled()) return;
        if (resize == null) {
            resize = ValueAnimator.ofInt(from, to);
            resize.addUpdateListener(a -> layoutContent((int) a.getAnimatedValue()));
        } else resize.setIntValues(from, to);
        resize.setDuration(duration);
        resize.start();
    }

    private void layoutContent(int height) {
        FrameLayout content = (FrameLayout) getChildAt(0);
        int inner = height - getPaddingTop() - getPaddingBottom();
        if (content.getWidth() <= 0 || inner <= 0) return;
        displayedHeight = height;
        if (content.getHeight() == inner) return;
        // 保留最终测量尺寸，只移动随高度变化的边界和浮层，避免逐帧测量文字。
        content.setBottom(content.getTop() + inner);
        for (int i = 0; i < content.getChildCount(); i++) {
            var child = content.getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            var params = (LayoutParams) child.getLayoutParams();
            if (params.height == LayoutParams.MATCH_PARENT) {
                // 通过 layout 让 ImageView 按当前可见区域重新计算居中裁剪矩阵。
                child.layout(child.getLeft(), child.getTop(), child.getRight(), inner - params.bottomMargin);
                continue;
            }
            int gravity = params.gravity & Gravity.VERTICAL_GRAVITY_MASK;
            int top;
            if (gravity == Gravity.BOTTOM) top = inner - params.bottomMargin - child.getHeight();
            else if (gravity == Gravity.CENTER_VERTICAL)
                top = (inner - child.getHeight()) / 2 + params.topMargin - params.bottomMargin;
            else continue;
            child.offsetTopAndBottom(top - child.getTop());
        }
    }

    void finishResize() {
        if (resize == null || !resize.isStarted()) return;
        resize.cancel();
        layoutContent(getHeight());
    }

    @Override protected void onDetachedFromWindow() {
        finishResize();
        super.onDetachedFromWindow();
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (resize != null && resize.isRunning()) layoutContent(displayedHeight);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        int height = Math.max(getMinimumHeight(), Math.round(width * ratio));
        int total = height + getPaddingTop() + getPaddingBottom();
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(total, MeasureSpec.EXACTLY));
    }
}
