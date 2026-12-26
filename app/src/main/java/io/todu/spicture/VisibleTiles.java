package io.todu.spicture;

import android.graphics.Rect;
import android.view.View;

import androidx.core.view.OneShotPreDrawListener;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;

/** 布局和滚动完成后按实际可见范围派发缩略图。预绑定的卡片先不访问文件。 */
final class VisibleTiles extends RecyclerView.OnScrollListener implements View.OnLayoutChangeListener {
    private final RecyclerView grid;
    private final Tiles tiles;
    private final Rect visible = new Rect();
    private final ArrayList<Tiles.Holder> arrivals = new ArrayList<>();
    private final ArrayList<Tiles.Holder> edges = new ArrayList<>();
    private OneShotPreDrawListener pending;
    private int direction, ahead = 1;
    private final boolean network;
    private final int generation;
    private long lastScroll;
    private boolean fast, ratiosPending, ratiosPosted;
    private boolean holdRatios;
    private final Runnable nextBatch = this::continueLoading;
    private final Runnable applySizes = this::applyRatios;
    private final Runnable settle = () -> resumeNetwork();
    private final Runnable forward = () -> warm(false);
    private final Runnable idle = () -> warm(true);

    VisibleTiles(RecyclerView grid, Tiles tiles) {
        this.grid = grid;
        this.tiles = tiles;
        network = tiles.water && tiles.g.album != null && tiles.g.album.startsWith("net:");
        generation = tiles.g.net.previews.directory();
        grid.addOnScrollListener(this);
        grid.addOnLayoutChangeListener(this);
    }

    @Override
    public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
        schedule();
    }

    @Override
    public void onScrolled(RecyclerView view, int dx, int dy) {
        if (dy != 0) {
            if (tiles.g.viewer == null) holdRatios = false;
            direction = Integer.signum(dy);
            if (network && current()) {
                ahead = direction;
                long now = android.os.SystemClock.uptimeMillis();
                long elapsed = Math.max(8, Math.min(48, now - lastScroll));
                lastScroll = now;
                if (Math.abs((long) dy) * 250 > grid.getHeight() * elapsed) {
                    fast = true;
                    tiles.g.net.previews.scrolling(true);
                }
                if (fast) {
                    grid.removeCallbacks(settle);
                    grid.postDelayed(settle, 85);
                }
            }
        }
        schedule();
    }

    private boolean current() {
        return grid.getAdapter() == tiles && tiles.g.grid == grid && !tiles.g.isDestroyed()
                && tiles.g.net.previews.directory() == generation;
    }

    @Override
    public void onScrollStateChanged(RecyclerView view, int state) {
        if (state == RecyclerView.SCROLL_STATE_IDLE) {
            if (grid.getPaddingTop() > 0) schedule();
            resumeRatios();
            // 滑动期间积累的媒体库事件只在当前列表停稳后读取一次。
            if (tiles.g.grid == grid) tiles.g.updates.resume();
        }
        if (network && state == RecyclerView.SCROLL_STATE_IDLE && current()) {
            grid.removeCallbacks(settle);
            schedule();
            grid.postOnAnimation(settle);
            grid.post(() -> {
                if (current()) tiles.g.net.resumeVisible(tiles);
            });
        }
    }

    // 同一批解码结果合并测量，拖动、惯性滚动和多选期间保持卡片位置。
    void ratioReady() {
        ratiosPending = true;
        resumeRatios();
    }

    private boolean canResize() {
        return !holdRatios && tiles.g.viewer == null && grid.getAdapter() == tiles
                && grid.isAttachedToWindow() && !grid.isLayoutSuppressed() && !tiles.g.isDestroyed()
                && (!network || current() && !tiles.g.net.previews.session().ended)
                && !tiles.g.selection.active
                && grid.getScrollState() == RecyclerView.SCROLL_STATE_IDLE;
    }

    void resumeRatios() {
        if (!ratiosPending || ratiosPosted || !canResize()) return;
        ratiosPosted = true;
        // 首页封面在下一帧测量前合并更新，避免淡入结束后还沿用占位高度。
        if (tiles.albums && tiles.g.grid == grid) grid.postOnAnimation(applySizes);
        else grid.postDelayed(applySizes, tiles.multiplier() > 1 ? 200 : 120);
    }

    private void applyRatios() {
        ratiosPosted = false;
        if (!canResize()) return;
        ratiosPending = false;
        // 只更新仍在原位置的卡片，不通知适配器重绑，不重置图片或滚动位置。
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            if (!(child instanceof WaterfallTile tile)) continue;
            int position = grid.getChildAdapterPosition(child);
            if (!tile.hasPendingRatio() || position == RecyclerView.NO_POSITION) continue;
            if (grid.getLayoutManager() instanceof WaterfallLayout layout) {
                layout.changing(position);
                if (tiles.multiplier() == 1) layout.requestSimpleAnimationsInNextLayout();
            }
            tile.applyPendingRatio();
        }
    }

    private void resumeNetwork() {
        if (!current()) return;
        if (fast) {
            fast = false;
            schedule();
            grid.invalidate();
        }
    }

    // 只预读邻近一屏，停止滚动后再向反方向和前方各补一小段。
    private void warm(boolean fill) {
        if (!current() || fast || tiles.g.net.previews.paused() || !grid.isShown()
                || grid.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) return;
        int first = Integer.MAX_VALUE, last = -1;
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            int pos = grid.getChildAdapterPosition(child);
            if (pos < 0 || pos >= tiles.rows.size() || !child.getLocalVisibleRect(visible)) continue;
            int index = tiles.rows.get(pos).index();
            if (index < 0) continue;
            first = Math.min(first, index);
            last = Math.max(last, index);
        }
        if (last < 0) {
            tiles.g.net.previews.prefetch(java.util.List.of(), 512, 0);
            return;
        }
        int count = Math.min(tiles.multiplier() == 1 ? 16 : 8, Math.max(tiles.columns, last - first + 1));
        var items = new ArrayList<Media>();
        for (int n = 1; n <= count; n++)
            append(items, ahead > 0 ? last + n : first - n);
        int aheadCount = items.size();
        if (fill) {
            for (int n = 1; n <= count; n++) {
                append(items, ahead > 0 ? first - n : last + n);
                append(items, ahead > 0 ? last + count + n : first - count - n);
            }
        }
        int width = (grid.getWidth() - grid.getPaddingLeft() - grid.getPaddingRight()) / tiles.columns;
        tiles.g.net.previews.prefetch(items, Math.max(1, width - tiles.g.dp(6)), aheadCount);
    }

    private void append(ArrayList<Media> items, int index) {
        var photos = tiles.g.photos;
        if (index >= 0 && index < photos.size()) items.add(photos.get(index));
    }

    void suspend() {
        grid.removeCallbacks(nextBatch);
        grid.removeCallbacks(applySizes);
        ratiosPosted = false;
        // 返回时可补齐缩略图，等用户再次滚动后才按新比例调整卡片高度。
        if (tiles.g.viewer != null) holdRatios = true;
        if (!network) return;
        grid.removeCallbacks(settle);
        grid.removeCallbacks(forward);
        grid.removeCallbacks(idle);
        fast = false;
        if (current()) {
            tiles.g.net.previews.stopNearby();
            tiles.g.net.previews.scrolling(false);
        }
    }

    void schedule() {
        if (pending == null) pending = OneShotPreDrawListener.add(grid, this::update);
    }

    void detach() {
        suspend();
        grid.removeOnScrollListener(this);
        grid.removeOnLayoutChangeListener(this);
        if (pending != null) pending.removeListener();
        pending = null;
    }

    private void continueLoading() {
        if (!current() || !grid.isShown() || tiles.g.viewer != null) return;
        schedule();
        grid.invalidate();
    }

    // 只保留本帧的卡片引用。下一帧按最新视口重选，快速滑过的项目无需排队。
    private boolean dispatchBatch(boolean idleNow, int center) {
        if (arrivals.isEmpty() && edges.isEmpty()) return false;
        int scale = tiles.multiplier();
        int budget = batchSize(scale, idleNow);
        if (scale > 1 && idleNow) {
            arrivals.sort(java.util.Comparator.comparingInt(h ->
                    Math.abs(h.itemView.getTop() + h.itemView.getHeight() / 2 - center)));
        } else {
            arrivals.sort((a, b) -> direction > 0
                    ? Integer.compare(b.itemView.getBottom(), a.itemView.getBottom())
                    : Integer.compare(a.itemView.getTop(), b.itemView.getTop()));
        }
        int visibleCount = Math.min(budget, arrivals.size());
        int edgeCount = Math.min(budget - visibleCount, edges.size());
        boolean remaining = visibleCount < arrivals.size() || edgeCount < edges.size();
        tiles.g.net.previews.prioritize(() -> {
            for (int i = 0; i < visibleCount; i++) tiles.startPreview(arrivals.get(i));
            for (int i = 0; i < edgeCount; i++) tiles.startPreview(edges.get(i));
        });
        arrivals.clear();
        edges.clear();
        return remaining;
    }

    static int batchSize(int scale, boolean idle) {
        if (scale == 1) return Integer.MAX_VALUE;
        return idle ? 8 : 5;
    }

    private void update() {
        pending = null;
        if (grid.getAdapter() != tiles || tiles.g.isDestroyed()) return;
        int count = grid.getChildCount();
        int top = grid.getPaddingTop(), bottom = grid.getHeight() - grid.getPaddingBottom();
        // 按视口实际裁剪位置判断遮挡，栏收起后露出的缩略图应立即加载。
        if (android.os.Build.VERSION.SDK_INT >= 31 && top > 0
                && grid.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams params) {
            top = Math.max(0, -params.topMargin);
            bottom = grid.getHeight() + params.bottomMargin;
        } else if (grid.getParent() instanceof PullRefresh pull) {
            top = Math.max(0, top - pull.rowHeight());
        }
        boolean glass = top > 0 && grid.isShown() && tiles.g.viewer == null && !tiles.g.selection.active;
        boolean ended = tiles.g.net.previews.session().ended;
        boolean idleNow = grid.getScrollState() == RecyclerView.SCROLL_STATE_IDLE;
        for (int i = 0; i < count; i++) {
            View child = grid.getChildAt(i);
            Tiles.Holder holder = (Tiles.Holder) grid.getChildViewHolder(child);
            if (holder.state == null && holder.cover == null) continue;
            // 已交付的缩略图随卡片复用，不必在每次滚动时逐层计算它的可见矩形。
            if (holder.delivered()) continue;
            if (ended || holder.getBindingAdapterPosition() == RecyclerView.NO_POSITION) {
                tiles.suspend(holder);
                continue;
            }
            // 栏内卡片被刷新容器裁剪，但仍参与磨砂绘制。滑动时保留在途任务，停稳后补齐。
            boolean underBar = glass && (child.getBottom() <= top || child.getTop() >= bottom)
                    && child.getBottom() > 0 && child.getTop() < grid.getHeight();
            if (!underBar && !holder.image.getLocalVisibleRect(visible)) {
                tiles.suspend(holder);
            } else if (!holder.started && (holder.cover != null || holder.image.getTag() instanceof Media)) {
                if (!underBar) arrivals.add(holder);
                else if (idleNow && !fast) edges.add(holder);
            }
        }
        boolean remaining = dispatchBatch(idleNow, (top + bottom) / 2);
        grid.removeCallbacks(nextBatch);
        if (remaining) grid.postOnAnimation(nextBatch);
        resumeRatios();
        if (network && current()) {
            var queue = tiles.g.net.previews;
            if (fast) queue.stopNearby();
            else if (direction != 0) queue.clearQueuedPreviews();
            if (!fast) queue.scrolling(false);
            grid.removeCallbacks(forward);
            grid.removeCallbacks(idle);
            if (!remaining && !fast && !queue.paused()) {
                grid.postDelayed(forward, 180);
                grid.postDelayed(idle, 1100);
            }
        }
        direction = 0;
    }
}
