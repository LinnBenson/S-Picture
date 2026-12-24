package io.todu.spicture;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.MotionEvent;

import androidx.recyclerview.widget.*;

/** 直接绘制在网格上方，不改变瀑布流列宽。只有索引可见时才接管右边缘触摸。 */
final class ScrollRail extends RecyclerView.ItemDecoration implements RecyclerView.OnItemTouchListener {
    private final RecyclerView grid;
    private final ScrollIndex index;
    private final Gallery g;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.Path clip = new android.graphics.Path();
    private FrostedShell glass;
    private final ValueAnimator fade = ValueAnimator.ofFloat(1, 0);
    private final Runnable hide = fade::start;
    private final String[] letters = new String[27];
    private final char[] yearDigits = new char[2];
    private final float margin, railWidth;
    private boolean dragging;
    private float opacity, fraction;
    private int target = -1, lastCode = -1;
    private String caption;

    private final RecyclerView.OnScrollListener listener = new RecyclerView.OnScrollListener() {
        @Override
        public void onScrolled(RecyclerView view, int dx, int dy) {
            if (!dragging && dy != 0) reveal();
        }

        @Override
        public void onScrollStateChanged(RecyclerView view, int state) {
            if (state == RecyclerView.SCROLL_STATE_IDLE && !dragging) delayHide();
        }
    };

    ScrollRail(RecyclerView grid, Tiles tiles) {
        this.grid = grid;
        g = tiles.g;
        index = new ScrollIndex(tiles);
        margin = g.dp(26);
        railWidth = g.dp(index.names ? 28 : 20);
        for (int i = 0; i < letters.length; i++)
            letters[i] = i == 0 ? "#" : Character.toString((char) ('A' + i - 1));
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        fade.setDuration(150);
        fade.addUpdateListener(a -> {
            opacity = (float) a.getAnimatedValue();
            grid.invalidate();
        });
        grid.addItemDecoration(this);
        grid.addOnScrollListener(listener);
        grid.addOnItemTouchListener(this);
    }

    void invalidateIndex() {
        index.invalidate();
        lastCode = -1;
    }

    void detach() {
        grid.removeCallbacks(hide);
        fade.cancel();
        grid.removeOnItemTouchListener(this);
        grid.removeOnScrollListener(listener);
        grid.removeItemDecoration(this);
    }

    private void reveal() {
        fade.cancel();
        opacity = 1;
        grid.removeCallbacks(hide);
        if (!dragging && grid.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) delayHide();
        grid.invalidate();
    }

    private void delayHide() {
        grid.removeCallbacks(hide);
        grid.postDelayed(hide, 650);
    }

    private int viewportHeight() {
        return grid.getHeight() - grid.getPaddingTop() - grid.getPaddingBottom();
    }

    private int firstVisible() {
        if (!grid.canScrollVertically(1)) return index.size() - 1;
        int first = index.size();
        for (int i = 0; i < grid.getChildCount(); i++) {
            var view = grid.getChildAt(i);
            if (view.getBottom() <= grid.getPaddingTop() || view.getTop() >= grid.getHeight() - grid.getPaddingBottom()) continue;
            int row = grid.getChildAdapterPosition(view);
            if (row >= 0) first = Math.min(first, row);
        }
        return Math.min(first, index.size() - 1);
    }

    @Override
    public void onDrawOver(Canvas canvas, RecyclerView parent, RecyclerView.State state) {
        float length = viewportHeight() - margin * 2;
        if (opacity <= 0 || length < g.dp(50) || index.size() < 2) return;
        index.prepare();
        int row = dragging ? Math.min(target, index.size() - 1) : firstVisible();
        if (row < 0) return;
        int save = canvas.save();
        canvas.translate(0, grid.getPaddingTop());
        int code = index.names ? index.letter(row) : index.month(row);
        if (!dragging) fraction = index.fraction(row);
        float x = grid.getWidth() - railWidth / 2 - g.dp(5);
        float y = margin + length * fraction;
        capsule(canvas, false, x - railWidth / 2, margin / 2,
                x + railWidth / 2, viewportHeight() - margin / 2);
        if (index.names) alphabet(canvas, x, length);
        else years(canvas, x, length);
        if (code != lastCode) {
            lastCode = code;
            if (index.names) caption = letters[code];
            else if (code == 0) caption = "—";
            else if (index.yearsOnly) caption = Integer.toString(code / 100);
            else {
                int month = code % 100;
                caption = code / 100 + (month < 10 ? ".0" : ".") + month;
            }
        }
        color(Screen.BLUE);
        canvas.drawCircle(x, y, g.dp(7), paint);
        if (index.names) {
            color(Screen.ON_ACCENT);
            canvas.drawText(letters[code], x, y + g.dp(3), paint);
            color(Screen.BLUE);
        }
        paint.setTextSize(g.dp(12));
        float right = x - railWidth / 2 - g.dp(4);
        float width = paint.measureText(caption) + g.dp(16);
        float half = g.dp(13);
        capsule(canvas, true, right - width, y - half, right, y + half);
        color(Screen.INK);
        canvas.drawText(caption, right - width / 2, y + g.dp(4), paint);
        canvas.restoreToCount(save);
    }

    private void capsule(Canvas canvas, boolean label, float l, float t, float r, float b) {
        if (glass == null) {
            for (var parent = grid.getParent(); parent != null; parent = parent.getParent()) {
                if (parent instanceof FrostedShell shell) {
                    glass = shell;
                    break;
                }
            }
        }
        float radius = Math.min(r - l, b - t) / 2;
        int save = opacity < 1 ? canvas.saveLayerAlpha(l, t, r, b, Math.round(255 * opacity)) : canvas.save();
        clip.rewind();
        clip.addRoundRect(l, t, r, b, radius, radius, android.graphics.Path.Direction.CW);
        canvas.clipPath(clip);
        boolean blurred = glass != null && glass.drawIndex(canvas, grid, label, (int) l, (int) t,
                (int) Math.ceil(r), (int) Math.ceil(b));
        canvas.drawColor(blurred ? AppTheme.color(0x70ffffff, 0x501c2530)
                : AppTheme.color(0xebf8fbff, 0xeb1c2530));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(g.dp(1));
        paint.setColor(AppTheme.color(0x400f2740, 0x50ffffff));
        canvas.drawPath(clip, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.restoreToCount(save);
    }

    private void color(int value) {
        paint.setColor(value);
        paint.setAlpha(Math.round(paint.getAlpha() * opacity));
    }

    private void alphabet(Canvas canvas, float x, float length) {
        float step = length / 26;
        int stride = Math.max(1, (int) Math.ceil(g.dp(13) / step));
        paint.setTextSize(g.dp(9));
        for (int i = 0; i <= 26; i++) {
            color(index.available(i) ? Screen.INK : AppTheme.color(0xffb5c1cf, 0xff627486));
            float y = margin + i * step;
            if (i % stride == 0) canvas.drawText(letters[index.slot(i)], x, y + g.dp(3), paint);
            else canvas.drawCircle(x, y, g.dp(1), paint);
        }
    }

    // 按屏幕高度抽样，长时间线也只查看屏幕上放得下的刻度。
    private void years(Canvas canvas, float x, float length) {
        int count = Math.max(1, Math.min(index.size() - 1, (int) (length / g.dp(13))));
        int previous = 0;
        float last = -margin;
        paint.setTextSize(g.dp(9));
        for (int i = 0; i <= count; i++) {
            float y = margin + length * i / count;
            int year = index.month(Math.round((index.size() - 1f) * i / count)) / 100;
            if (year > 0 && year != previous && y - last >= g.dp(23)) {
                color(Screen.INK);
                // 仅缩写刻度，定位和拖动浮窗仍用完整年份。
                yearDigits[0] = (char) ('0' + year / 10 % 10);
                yearDigits[1] = (char) ('0' + year % 10);
                canvas.drawText(yearDigits, 0, 2, x, y + g.dp(3), paint);
                last = y;
                previous = year;
            } else {
                color(AppTheme.color(0xffbac8d7, 0xff627486));
                canvas.drawCircle(x, y, g.dp(1.5f), paint);
            }
        }
    }

    @Override
    public boolean onInterceptTouchEvent(RecyclerView view, MotionEvent event) {
        if (event.getActionMasked() != MotionEvent.ACTION_DOWN || opacity < .25f
                || event.getX() < grid.getWidth() - g.dp(40) || index.size() < 2
                || viewportHeight() - 2 * margin < g.dp(50)) return false;
        dragging = true;
        grid.stopScroll();
        grid.getParent().requestDisallowInterceptTouchEvent(true);
        reveal();
        seek(event.getY());
        return true;
    }

    private void seek(float y) {
        if (index.size() < 2) return;
        index.prepare();
        fraction = Math.max(0, Math.min(1, (y - grid.getPaddingTop() - margin) / (viewportHeight() - 2 * margin)));
        int row = index.target(fraction);
        grid.invalidate();
        if (row == target) return;
        target = row;
        var manager = grid.getLayoutManager();
        if (manager instanceof StaggeredGridLayoutManager flow)
            flow.scrollToPositionWithOffset(row, 0);
        else if (manager instanceof GridLayoutManager gridLayout)
            gridLayout.scrollToPositionWithOffset(row, 0);
    }

    @Override
    public void onTouchEvent(RecyclerView view, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE -> seek(event.getY());
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false;
                target = -1;
                grid.getParent().requestDisallowInterceptTouchEvent(false);
                delayHide();
                grid.invalidate();
            }
        }
    }

    @Override
    public void onRequestDisallowInterceptTouchEvent(boolean disallow) {}
}
