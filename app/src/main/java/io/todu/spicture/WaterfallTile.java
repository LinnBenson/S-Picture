package io.todu.spicture;

import android.content.Context;
import android.widget.FrameLayout;

/** 首次绑定可能早于网格布局，等瀑布流确定列宽后再计算缩略图高度。 */
final class WaterfallTile extends FrameLayout {
    // 布局使用高宽比，横向 4:3 的图标卡片高为列宽的四分之三。
    static final float ICON_RATIO = 3f / 4f;
    // 保留常见 20:9 截图的完整高度，只对列表里的超长照片和封面限高。
    static final float MAX_PHOTO_RATIO = 2.25f;
    private float ratio = 1;
    private float pendingRatio;

    // 分屏按实际内容宽度选列，常规手机保留双列，极窄窗口避免文字和图标重叠。
    static int contentWidth(int width, boolean sideNavigation) {
        return width - (sideNavigation ? 72 : 0) - 2 * (Screen.GUTTER - Tiles.TILE_INSET);
    }

    static int columns(int available, boolean foldableLandscape) {
        if (available < 252) return 1;
        if (available < 492) return 2;
        if (available < 688) return 3;
        // 横向大屏折叠设备保留四列，避免进入相册后因侧栏消失又多出一列。
        if (foldableLandscape || available < 1024) return 4;
        if (available < 1120) return 5;
        if (available < 1232) return 6;
        return Math.max(7, available / 164);
    }

    WaterfallTile(Context context) {
        super(context);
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

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        int height = Math.max(getMinimumHeight(), Math.round(width * ratio));
        int total = height + getPaddingTop() + getPaddingBottom();
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(total, MeasureSpec.EXACTLY));
    }
}
