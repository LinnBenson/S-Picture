package io.todu.spicture;

import android.graphics.*;
import android.os.Build;
import android.view.View;
import android.widget.LinearLayout;
import androidx.recyclerview.widget.RecyclerView;

/** 网格延伸到系统栏，刷新容器裁出正常显示区域，栏内只绘制同位置的模糊图层。 */
final class FrostedShell extends LinearLayout {
    private final Gallery g;
    private final boolean side;
    private final RenderNode tiles = new RenderNode("网格内容");
    private final int[] origin = new int[2], position = new int[2];
    private final Band top = new Band("顶部磨砂");
    private final Band bottom = new Band("底部磨砂");

    // 查看页覆盖网格时保留绘制指令，返回和下滑退出直接复用同一层背景。
    private static final class Band {
        final RenderNode node;
        int x, y, width, height;

        Band(String name) {
            node = blurNode(name);
        }
    }
    private final int scale;

    FrostedShell(Gallery g) {
        super(g);
        this.g = g;
        side = g.wide();
        setOrientation(side ? HORIZONTAL : VERTICAL);
        setGravity(android.view.Gravity.CENTER_VERTICAL);
        scale = sampleScale(g);
    }

    static int sampleScale(Gallery g) {
        return Math.max(4, g.dp(4));
    }

    static RenderNode blurNode(String name) {
        var node = new RenderNode(name);
        if (Build.VERSION.SDK_INT >= 31)
            node.setRenderEffect(RenderEffect.createBlurEffect(3.5f, 3.5f, Shader.TileMode.CLAMP));
        return node;
    }

    static int tint(boolean upper) {
        if (AppTheme.dark) return upper ? 0xbd10151c : 0xc51c2530;
        return upper ? 0x70f8fbff : 0x80ffffff;
    }

    private RecyclerView grid;
    private int header, navigation;

    // 网格和两条磨砂背景共用同一份绘制指令，保留缩略图淡入、圆角和透明底。
    RecyclerView createGrid() {
        if (Build.VERSION.SDK_INT < 31) return new RecyclerView(g);
        return new RecyclerView(g) {
            @Override protected void dispatchDraw(Canvas canvas) {
                if (grid != this || !canvas.isHardwareAccelerated()) {
                    super.dispatchDraw(canvas);
                    return;
                }
                tiles.setPosition(0, 0, getWidth(), getHeight());
                var recording = tiles.beginRecording();
                try {
                    super.dispatchDraw(recording);
                } finally {
                    tiles.endRecording();
                }
                canvas.drawRenderNode(tiles);
            }

            @Override protected void onDetachedFromWindow() {
                super.onDetachedFromWindow();
                tiles.discardDisplayList();
            }
        };
    }

    void watch(RecyclerView list, LinearLayout body, View nav) {
        if (Build.VERSION.SDK_INT < 31) return;
        grid = list;
        for (int i = 0; i < body.getChildCount(); i++)
            header += body.getChildAt(i).getLayoutParams().height;
        if (!side && nav != null) {
            navigation = nav.getLayoutParams().height;
            nav.setBackground(null);
        }
        list.setClipToPadding(false);
        if (side) {
            // 任务栏伸缩时根窗口大小可能不变，视口重新布局后同步更新磨砂裁剪边界。
            View viewport = (View) list.getParent();
            viewport.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
                if (b != oldB || t != oldT || l != oldL || r != oldR) g.root.invalidate();
            });
        }
        updateBounds();
    }

    // 负边距只扩大实际布局范围。等量的内边距让首尾项仍能完整停在两栏之间。
    private void updateBounds() {
        int above = header + g.root.getPaddingTop();
        int below = navigation + g.root.getPaddingBottom();
        if (grid.getPaddingTop() == above && grid.getPaddingBottom() == below) return;
        var params = (MarginLayoutParams) grid.getLayoutParams();
        params.topMargin = -above;
        params.bottomMargin = -below;
        grid.setPadding(grid.getPaddingLeft(), above, grid.getPaddingRight(), below);
    }

    @Override protected void onMeasure(int width, int height) {
        if (grid != null) updateBounds();
        super.onMeasure(width, height);
    }

    // 在根容器绘制，底色延伸到系统栏，标题和按钮始终在模糊层之外。
    void drawGlass(Canvas canvas) {
        // 编辑页隐藏了查看层，系统栏直接沿用编辑页底色。
        if (g.viewer != null && g.viewer.editor != null) return;
        var list = grid;
        if (g.selection.active || list == null || !list.isShown() || list.getHeight() == 0) return;
        g.root.getLocationInWindow(origin);
        View viewport = (View) list.getParent();
        // 入场动画会临时下移视口，磨砂边界必须始终取布局终点，避免动画结束后留下白缝。
        View body = (View) viewport.getParent();
        body.getLocationInWindow(position);
        int x = position[0] - origin[0] + viewport.getLeft();
        int y = position[1] - origin[1] + viewport.getTop();
        int edge = y + viewport.getHeight();
        int left = side ? x : 0;
        // 下拉刷新只移动网格内容，不移动上下栏。
        position[0] += viewport.getLeft() + Math.round(list.getX());
        position[1] += viewport.getTop() + Math.round(list.getY());
        drawBand(canvas, top, left, 0, y);
        drawBand(canvas, bottom, left, edge, g.root.getHeight());
    }

    private void drawBand(Canvas canvas, Band band,
                          int left, int start, int end) {
        int width = g.root.getWidth() - left, height = end - start;
        if (height <= 0 || width <= 0) return;
        boolean upper = band == top;
        int save = canvas.save();
        canvas.clipRect(left, start, left + width, end);
        canvas.translate(left, start);
        canvas.drawColor(Screen.BG);
        if (canvas.isHardwareAccelerated()) {
            // 只在栏的位置和尺寸变化时重录取样区域，滚动和图片更新由网格节点同步。
            // 内屏底边只有很窄的手势栏，向上多取一个模糊半径，避免仅采到卡片间隙。
            int bleed = !upper && side ? scale * 4 : 0;
            int x = position[0] - origin[0] - left;
            int y = position[1] - origin[1] - start + bleed;
            var node = band.node;
            if (!node.hasDisplayList() || band.x != x || band.y != y
                    || band.width != width || band.height != height) {
                band.x = x;
                band.y = y;
                band.width = width;
                band.height = height;
                node.setPosition(0, 0, (width + scale - 1) / scale, (height + bleed + scale - 1) / scale);
                var layer = node.beginRecording();
                layer.drawColor(Screen.BG);
                layer.scale(1f / scale, 1f / scale);
                layer.translate(x, y);
                layer.drawRenderNode(tiles);
                node.endRecording();
            }
            int state = canvas.save();
            canvas.translate(0, -bleed);
            canvas.scale(scale, scale);
            canvas.drawRenderNode(node);
            canvas.restoreToCount(state);
        }
        canvas.drawColor(tint(upper));
        canvas.restoreToCount(save);
    }
}
