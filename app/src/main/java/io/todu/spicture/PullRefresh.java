package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.animation.ValueAnimator;
import android.graphics.*;
import android.view.*;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.RecyclerView;

/** 只有从列表顶部开始的单指下拉才接管事件，拖动相册名时由 ItemTouchHelper 处理。 */
final class PullRefresh extends FrameLayout {
    private final Gallery g;
    private final RecyclerView list;
    private View content, firstRow;
    private volatile boolean detached;

    // 空相册也保留刷新容器，提示、重试按钮与列表使用相同的回弹距离。
    android.widget.LinearLayout emptyPanel() {
        list.setVisibility(GONE);
        var panel = g.box(true);
        content = panel;
        bindRefresh(panel);
        addView(panel, -1, -1);
        return panel;
    }

    boolean detached() { return detached; }

    @Override
    protected void onDetachedFromWindow() {
        detached = true;
        if (spring != null) spring.cancel();
        super.onDetachedFromWindow();
    }

    private enum Phase {
        PULL,
        READY,
        BUSY,
        DONE,
        FAILED
    }

    private Phase phase = Phase.PULL;
    private final int slop, threshold;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curve = new Path();
    private float x, y, pull;
    private boolean eligible;
    private ValueAnimator spring;

    PullRefresh(Gallery g, RecyclerView grid) {
        super(g);
        this.g = g;
        list = grid;
        content = grid;
        threshold = g.dp(56);
        slop = ViewConfiguration.get(g).getScaledTouchSlop();
        setWillNotDraw(false);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        addView(list);
        list.setOverScrollMode(OVER_SCROLL_NEVER);
        bindRefresh(grid);
    }

    // 搜索条和日期条共享首项的滚动偏移，无需在滚动时反复测量标题栏。
    void follow(View row) {
        firstRow = row;
        var params = new LayoutParams(-1, g.dp(ViewModes.ROW_HEIGHT));
        params.leftMargin = params.rightMargin = g.dp(Screen.GUTTER);
        addView(row, params);
        list.setClipToPadding(false);
        if (android.os.Build.VERSION.SDK_INT < 31)
            list.setPadding(list.getPaddingLeft(), params.height, list.getPaddingRight(), list.getPaddingBottom());
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(RecyclerView grid, int dx, int dy) {
                alignRow();
            }

            @Override public void onScrollStateChanged(RecyclerView grid, int state) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING && row instanceof SearchField field)
                    field.dismiss();
            }
        });
        list.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> alignRow());
    }

    int rowHeight() {
        return firstRow == null ? 0 : firstRow.getLayoutParams().height;
    }

    // 拖选和索引共用网格坐标。跳到非首项后，首行会随列表移出视口。
    static int viewportTop(RecyclerView grid, boolean includeRow) {
        int row = includeRow && grid.getParent() instanceof PullRefresh pull ? pull.visibleRowHeight() : 0;
        return Math.max(0, row - Math.round(grid.getY()));
    }

    private int visibleRowHeight() {
        return firstRow == null ? 0 : Math.max(0, Math.round(firstRow.getY()) + firstRow.getHeight());
    }

    private void alignRow() {
        if (firstRow == null) return;
        var manager = list.getLayoutManager();
        var first = manager == null ? null : manager.findViewByPosition(0);
        int offset = first != null ? manager.getDecoratedTop(first) - list.getPaddingTop()
                : list.getChildCount() == 0 ? 0 : -rowHeight();
        firstRow.setTranslationY(Math.min(0, offset) + list.getTranslationY());
    }

    private void bindRefresh(View target) {
        androidx.core.view.ViewCompat.addAccessibilityAction(
                target,
                g.album == null ? tr(R.string.ui_refresh_library) : tr(R.string.ui_refresh_album),
                (v, args) -> requestRefresh());
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        // 只有系统取消整个手势才回滚，接管子控件产生的 CANCEL 不代表用户取消。
        if (e.getActionMasked() == MotionEvent.ACTION_CANCEL
                && list.getAdapter() instanceof Tiles tiles) tiles.cancelDrag();
        return super.dispatchTouchEvent(e);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                x = e.getX();
                y = e.getY();
                eligible =
                        !g.selection.active && phase == Phase.PULL
                                && (spring == null || !spring.isRunning())
                                && !canScrollUp()
                                && list.getScrollState() == RecyclerView.SCROLL_STATE_IDLE;
            }
            case MotionEvent.ACTION_POINTER_DOWN -> eligible = false;
            case MotionEvent.ACTION_MOVE -> {
                float dy = e.getY() - y;
                if (dy < -slop
                        || Math.abs(e.getX() - x) > Math.max(slop, dy)
                        || canScrollUp()) eligible = false;
                if (eligible && dy > slop) {
                    move(dy - slop);
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (phase == Phase.BUSY || phase == Phase.DONE || phase == Phase.FAILED) return true;
        if (e.getPointerCount() > 1) eligible = false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE -> move(Math.max(0, e.getY() - y - slop));
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                boolean reload =
                        eligible
                                && pull >= threshold
                                && e.getActionMasked() == MotionEvent.ACTION_UP;
                eligible = false;
                if (!reload || !requestRefresh()) {
                    phase = Phase.PULL;
                    settle(0);
                }
            }
        }
        return true;
    }

    private boolean canScrollUp() {
        if (content instanceof android.widget.LinearLayout panel && panel.getChildCount() > 0)
            return panel.getChildAt(0).canScrollVertically(-1);
        return content.canScrollVertically(-1);
    }

    private boolean requestRefresh() {
        if (detached || g.grid != list || (phase != Phase.PULL && phase != Phase.READY) || canScrollUp()) return false;
        if (!g.refreshLibrary(this)) return false;
        phase = Phase.BUSY;
        settle(g.dp(46));
        return true;
    }

    private void move(float distance) {
        float value = threshold * 1.75f * distance / (distance + threshold);
        var next = value >= threshold ? Phase.READY : Phase.PULL;
        if (next == Phase.READY && phase != next) g.taps.hold(this);
        phase = next;
        stretch(value);
    }

    private void stretch(float value) {
        pull = Math.max(0, value);
        content.setTranslationY(pull);
        alignRow();
        if (content == list && list.getPaddingTop() > 0) g.root.invalidate();
        invalidate();
    }

    private void settle(float target) {
        if (spring != null) spring.cancel();
        spring = ValueAnimator.ofFloat(pull, target);
        spring.setDuration(260);
        spring.setInterpolator(new OvershootInterpolator(.8f));
        spring.addUpdateListener(a -> stretch((float) a.getAnimatedValue()));
        spring.start();
    }

    void finish(boolean success) {
        if (detached || phase != Phase.BUSY) return;
        phase = success ? Phase.DONE : Phase.FAILED;
        invalidate();
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(
                        () -> {
                            if (detached) return;
                            phase = Phase.PULL;
                            settle(0);
                        },
                        240);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (pull <= 0) return;
        boolean busy = phase == Phase.BUSY;
        float t = Math.min(1, pull / threshold);
        float unit = g.getResources().getDisplayMetrics().density;
        float stretch = phase == Phase.PULL || phase == Phase.READY ? pull / unit * .16f : 0;
        float radius = Math.min(16, pull / unit * .37f);
        c.save();
        c.translate(getWidth() * .5f, pull * .53f);
        c.scale(unit, unit);
        paint.setStyle(Paint.Style.FILL);
        boolean armed = phase == Phase.READY || phase == Phase.DONE;
        paint.setColor(armed ? Screen.BLUE : Screen.ACTIVE);
        // 用两段贝塞尔曲线连接弹性颈部与圆形主体，松手后收拢为进度环。
        curve.rewind();
        curve.moveTo(-radius, 0);
        curve.cubicTo(
                -radius, -radius * .6f, -radius * .38f, -radius - stretch, 0, -radius - stretch);
        curve.cubicTo(radius * .38f, -radius - stretch, radius, -radius * .6f, radius, 0);
        curve.arcTo(-radius, -radius, radius, radius, 0, 180, false);
        curve.close();
        c.drawPath(curve, paint);
        paint.setColor(armed ? Screen.ON_ACCENT : phase == Phase.FAILED ? Screen.DANGER : Screen.BLUE);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.8f);
        float scale = radius / 16;
        c.scale(scale, scale);
        if (busy) {
            c.drawArc(
                    -7,
                    -7,
                    7,
                    7,
                    (android.os.SystemClock.uptimeMillis() % 900) * .4f,
                    255,
                    false,
                    paint);
            postInvalidateOnAnimation();
        } else if (phase == Phase.DONE) {
            curve.rewind();
            curve.moveTo(-6, 0);
            curve.lineTo(-2, 4);
            curve.lineTo(6, -4);
            c.drawPath(curve, paint);
        } else if (phase == Phase.FAILED) {
            c.drawLine(0, -6, 0, 1, paint);
            c.drawPoint(0, 6, paint);
        } else {
            c.rotate(180 * Math.max(0, (t - .68f) / .32f));
            c.drawLine(0, -6, 0, 6, paint);
            curve.rewind();
            curve.moveTo(-5, 1);
            curve.lineTo(0, 6);
            curve.lineTo(5, 1);
            c.drawPath(curve, paint);
        }
        c.restore();
    }
}
