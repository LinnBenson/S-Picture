package io.todu.spicture;

import android.graphics.*;
import android.os.Build;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import androidx.recyclerview.widget.RecyclerView;

/** 网格延伸到系统栏，刷新容器裁出正常显示区域，栏内只绘制同位置的模糊图层。 */
final class FrostedShell extends LinearLayout {
    private final Gallery g;
    private static final int FLOAT_HEIGHT = 56;
    static final int CAPSULE_MARGIN = 12;
    static final int CLEARANCE = FLOAT_HEIGHT + CAPSULE_MARGIN + 12;
    private Band floating, railGlass, labelGlass;
    private final RenderNode tiles = new RenderNode("网格内容");
    private final Band top = new Band("顶部磨砂");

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
        setOrientation(VERTICAL);
        setGravity(android.view.Gravity.CENTER_VERTICAL);
        scale = sampleScale(g);
    }

    // 导航和照片工具条共用按钮中心间距，胶囊两端各留一个页面边距。
    static int capsuleWidth(int count) {
        return 2 * Screen.GUTTER + 60 * count;
    }

    // 悬浮层是内容的同级视图，取样不会包含导航自身，切页时图标也不随正文移动。
    View floatNavigation(View rail) {
        var panel = new FrameLayout(g) {
            @Override protected void dispatchDraw(Canvas canvas) {
                if (floating != null && canvas.isHardwareAccelerated()) {
                    // 胶囊和页面同属根容器。按布局位置取样，避免把横滑首帧的屏外偏移缓存到磨砂层。
                    int x = FrostedShell.this.getLeft() - getLeft();
                    int y = FrostedShell.this.getTop() - Math.round(getY());
                    if (grid != null) {
                        View viewport = (View) grid.getParent();
                        View body = (View) viewport.getParent();
                        x += body.getLeft() + viewport.getLeft() + Math.round(grid.getX());
                        y += body.getTop() + viewport.getTop() + Math.round(grid.getY());
                    }
                    drawBand(canvas, floating, 0, 0, getHeight(), getWidth(), x, y);
                }
                super.dispatchDraw(canvas);
            }
        };
        if (Build.VERSION.SDK_INT >= 31) floating = new Band("悬浮导航磨砂");
        panel.setBackground(g.shape(Screen.SURFACE, FLOAT_HEIGHT / 2));
        panel.setClipToOutline(true);
        var border = g.shape(Color.TRANSPARENT, FLOAT_HEIGHT / 2);
        border.setStroke(Math.max(1, g.dp(.5f)), AppTheme.color(0x480f2740, 0x50ffffff));
        panel.setForeground(border);
        panel.setClickable(true);
        panel.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        panel.addView(rail, -1, -1);
        var params = new FrameLayout.LayoutParams(g.dp(capsuleWidth(3)), g.dp(FLOAT_HEIGHT),
                android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
        params.bottomMargin = g.dp(CAPSULE_MARGIN);
        g.root.addView(panel, params);
        return panel;
    }

    // 设置页没有网格，直接复用正文的绘制指令，避免为磨砂重复绘制控件。
    @Override protected void dispatchDraw(Canvas canvas) {
        if (floating == null || grid != null || !canvas.isHardwareAccelerated()) {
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
    private int header;
    private View navigation;
    private LinearLayout headings;
    private boolean fullscreen;
    private int rowHeight;

    // 收起前确定滚动终点，避免惯性滚动已经到底后再改变列表长度。
    void fullscreen(boolean enabled) {
        if (fullscreen == enabled) return;
        fullscreen = enabled;
        requestLayout();
    }

    // 网格、顶部磨砂和悬浮胶囊共用同一份绘制指令，保留缩略图淡入、圆角和透明底。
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
        rowHeight = list.getParent() instanceof PullRefresh pull ? pull.rowHeight() : 0;
        headings = body;
        navigation = nav;
        list.setClipToPadding(false);
        // 根容器缓存了磨砂裁剪区域，视口重新布局后需同步更新，滚动时无需重录。
        View viewport = (View) list.getParent();
        viewport.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (b != oldB || t != oldT || l != oldL || r != oldR) g.root.invalidate();
        });
        updateBounds();
    }

    // 负边距只扩大实际布局范围。等量的内边距让首尾项仍能完整停在两栏之间。
    private void updateBounds() {
        // 搜索栏在标题下展开时，磨砂区域与网格起点一起移动。
        if (!g.selection.active || header == 0) {
            header = 0;
            for (int i = 0; i < headings.getChildCount(); i++) {
                var child = headings.getChildAt(i);
                if (child == grid.getParent()) break;
                if (child.getVisibility() != GONE) header += Math.max(0, child.getLayoutParams().height);
            }
        }
        int above = header + g.root.getPaddingTop();
        boolean showNav = navigation != null && navigation.getVisibility() == VISIBLE;
        int below = g.root.getPaddingBottom();
        // 只给列表末尾留出导航高度，滚动时内容仍铺到手势区。
        int inset = above + rowHeight;
        int padding = below + (showNav ? g.dp(CLEARANCE) : 0);
        var params = (MarginLayoutParams) grid.getLayoutParams();
        // 上下栏移出时视口同步扩大，抵消外层位移以保持网格尺寸不变。
        var outer = (MarginLayoutParams) getLayoutParams();
        // 全屏时末尾与两侧等宽，卡片自身的内边距已在各方向统一。
        if (fullscreen) padding = grid.getPaddingLeft();
        params.topMargin = -above - outer.topMargin;
        params.bottomMargin = -below - outer.bottomMargin;
        if (grid.getPaddingTop() == inset && grid.getPaddingBottom() == padding) return;
        // 搜索栏展开和收起时，列起点仍是旧坐标。只在顶部平移已有卡片，避免重绑缩略图。
        int delta = inset - grid.getPaddingTop();
        if (delta != 0 && grid.getChildCount() > 0
                && grid.getLayoutManager() instanceof WaterfallLayout layout && PhotoAnchor.atTop(grid))
            layout.offsetChildrenVertical(delta);
        grid.setPadding(grid.getPaddingLeft(), inset, grid.getPaddingRight(), padding);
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
        View viewport = (View) list.getParent();
        View body = (View) viewport.getParent();
        // 正文和视口都可能正在做入场动画。按相对根容器的布局坐标裁剪，
        // 避免根容器把某一帧的临时位移保留到动画结束后。
        int x = getLeft() + body.getLeft() + viewport.getLeft();
        int y = getTop() + body.getTop() + viewport.getTop();
        // 下拉刷新只移动网格内容，不移动上下栏。
        int sourceX = x + Math.round(list.getX());
        int sourceY = y + Math.round(list.getY());
        int width = g.root.getWidth() - x;
        drawBand(canvas, top, x, 0, y, width, sourceX, sourceY);
        drawGestureArea(canvas, false);
    }

    // 手势区在正文裁剪范围外。切页时旧页移动外壳，新页移动正文，两者分别跟随各自的动画。
    void drawGestureArea(Canvas canvas, boolean exiting) {
        if (!canvas.isHardwareAccelerated() || getHeight() == 0) return;
        View body = getChildAt(0);
        if (body == null) return;
        int edge = getBottom();
        int bottom = g.root.getHeight();
        if (edge >= bottom) return;
        float left = getX() + body.getX();
        int alpha = Math.round(255 * getAlpha() * body.getAlpha());
        if (alpha == 0) return;
        int save = canvas.save();
        canvas.clipRect(left, edge, left + body.getWidth(), bottom);
        if (alpha < 255) canvas.saveLayerAlpha(left, edge, left + body.getWidth(), bottom, alpha);
        if (exiting) canvas.drawColor(Screen.BG);
        if (grid != null && grid.getParent() instanceof View viewport && grid.isShown()) {
            canvas.translate(left + viewport.getX() + grid.getX(),
                    getY() + body.getY() + viewport.getY() + grid.getY());
            canvas.drawRenderNode(tiles);
        }
        canvas.restoreToCount(save);
    }

    // 装饰层在网格录制结束后绘制，直接取样原网格，不把索引本身录进模糊背景。
    boolean drawIndex(Canvas canvas, RecyclerView source, boolean label, int left, int top, int right, int bottom,
                      int originY) {
        if (source != grid || !canvas.isHardwareAccelerated() || !tiles.hasDisplayList()) return false;
        if (label && labelGlass == null) labelGlass = new Band("索引浮签");
        if (!label && railGlass == null) railGlass = new Band("滚动索引");
        drawBand(canvas, label ? labelGlass : railGlass, left, top, bottom, right - left, 0, -originY);
        return true;
    }

    private void drawBand(Canvas canvas, Band band,
                          int left, int start, int end, int width, int sourceX, int sourceY) {
        int height = end - start;
        if (height <= 0 || width <= 0) return;
        boolean upper = band == top;
        int save = canvas.save();
        canvas.clipRect(left, start, left + width, end);
        canvas.translate(left, start);
        canvas.drawColor(Screen.BG);
        if (canvas.isHardwareAccelerated()) {
            // 只在栏的位置和尺寸变化时重录取样区域，滚动和图片更新由网格节点同步。
            int x = sourceX - left;
            int y = sourceY - start;
            var node = band.node;
            if (!node.hasDisplayList() || band.x != x || band.y != y
                    || band.width != width || band.height != height) {
                band.x = x;
                band.y = y;
                band.width = width;
                band.height = height;
                node.setPosition(0, 0, (width + scale - 1) / scale, (height + scale - 1) / scale);
                var layer = node.beginRecording();
                layer.drawColor(Screen.BG);
                layer.scale(1f / scale, 1f / scale);
                layer.translate(x, y);
                layer.drawRenderNode(tiles);
                node.endRecording();
            }
            int state = canvas.save();
            canvas.scale(scale, scale);
            canvas.drawRenderNode(node);
            canvas.restoreToCount(state);
        }
        canvas.drawColor(tint(upper));
        canvas.restoreToCount(save);
    }
}
