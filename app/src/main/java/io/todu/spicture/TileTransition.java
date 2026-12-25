package io.todu.spicture;

import android.animation.ValueAnimator;
import android.graphics.Rect;
import android.graphics.RenderNode;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.*;

import androidx.core.view.OneShotPreDrawListener;
import androidx.recyclerview.widget.*;

import java.util.*;

/** 同一列表重建时只记录可见卡片，按内容匹配新位置，不依赖可能变化的行号。 */
final class TileTransition {
    private record Key(int type, Object id) {}
    private record Card(int position, Rect bounds, RenderNode node) {}
    private final Map<Key, Card> before = new LinkedHashMap<>();
    private final int size;
    private final boolean atTop, reflow, zoom;

    private TileTransition(RecyclerView grid, Tiles tiles, boolean zoom) {
        this.zoom = zoom;
        reflow = zoom || !tiles.g.tab && (tiles.water != tiles.g.flow
                || tiles.timeline && tiles.level != tiles.g.level);
        size = tiles.rows.size();
        atTop = PhotoAnchor.atTop(grid);
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            if (zoom && child.getAnimation() != null) child.clearAnimation();
            int pos = grid.getChildAdapterPosition(child);
            if (pos < 0 || child.getBottom() <= 0 || child.getTop() >= grid.getHeight()) continue;
            Key key = key(tiles, pos);
            if (key == null) continue;
            Rect rect = new Rect();
            child.getHitRect(rect);
            if (rect.isEmpty()) continue;
            // 切换布局时只保存坐标，不录制整屏旧卡片，也不让离屏项目在新页面上叠绘。
            if (reflow) {
                before.put(key, new Card(pos, rect, null));
                continue;
            }
            // 记录绘制命令，避免为高分辨率屏幕分配整屏位图。
            RenderNode node = new RenderNode("Tile");
            node.setPosition(0, 0, child.getWidth(), child.getHeight());
            child.draw(node.beginRecording());
            node.endRecording();
            before.put(key, new Card(pos, rect, node));
        }
    }

    static TileTransition capture(Gallery g) {
        RecyclerView grid = g.grid;
        if (grid == null || !grid.isShown() || !grid.isHardwareAccelerated()
                || !ValueAnimator.areAnimatorsEnabled() || grid.getChildCount() == 0
                || !(grid.getAdapter() instanceof Tiles old) || g.anchor >= 0
                || old.windowWidth != g.width()
                || old.windowHeight != g.getResources().getConfiguration().screenHeightDp
                || old.hiddenOnly != (g.inMore && g.album == null)
                || old.albums != (g.tab && g.album == null)
                || g.tab && old.water != (g.album != null)) return null;
        return new TileTransition(grid, old, false);
    }

    // 列数变化只记录可见卡片的位置，等新列宽布局完成后再启动变换。
    static void prepareZoom(RecyclerView grid, Tiles tiles) {
        if (!grid.isShown() || !grid.isHardwareAccelerated() || !ValueAnimator.areAnimatorsEnabled()) return;
        var transition = new TileTransition(grid, tiles, true);
        transition.prepare(grid, tiles, grid);
    }

    private static Key key(Tiles tiles, int pos) {
        var row = tiles.rows.get(pos);
        if (row.key() != null) return new Key(1, row.key());
        if (row.text() != null) return new Key(2, row.text());
        var photos = tiles.g.photos;
        if (row.index() < 0 || row.index() >= photos.size()) return null;
        Media m = photos.get(row.index());
        return new Key(3, m.remote != null ? m.remote : m.uri);
    }

    // 滚动后优先锚定仍存在的照片；在列表顶部则保留展示新增首项的空间。
    boolean prepare(RecyclerView grid, Tiles tiles, ViewGroup body) {
        if (before.isEmpty()) return false;
        if (reflow) {
            OneShotPreDrawListener.add(body, () -> play(grid, tiles, body));
            return true;
        }
        // 媒体替换后，行数不变时也要比较屏内内容。
        if (size == tiles.rows.size() && before.entrySet().stream().allMatch(entry ->
                entry.getKey().equals(key(tiles, entry.getValue().position)))) return false;
        if (!tiles.albums && !atTop) {
            // 常见的单项增删只在旧位置附近查找，避免从头遍历大型相册。
            int first = before.values().iterator().next().position;
            int start = Math.max(0, first - Math.abs(size - tiles.rows.size()) - 32);
            for (int i = start; i < tiles.rows.size(); i++) {
                Card card = before.get(key(tiles, i));
                if (card == null) continue;
                int offset = card.bounds.top - grid.getPaddingTop();
                if (grid.getLayoutManager() instanceof StaggeredGridLayoutManager flow)
                    flow.scrollToPositionWithOffset(i, offset);
                else ((GridLayoutManager) grid.getLayoutManager()).scrollToPositionWithOffset(i, offset);
                break;
            }
        }
        OneShotPreDrawListener.add(body, () -> play(grid, tiles, body));
        return true;
    }

    private void play(RecyclerView grid, Tiles tiles, ViewGroup body) {
        if (tiles.g.grid != grid || grid.getAdapter() != tiles) return;
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            int pos = grid.getChildAdapterPosition(child);
            if (pos < 0) continue;
            if (zoom && (child.getBottom() <= 0 || child.getTop() >= grid.getHeight())) continue;
            Card card = before.remove(key(tiles, pos));
            // 密集布局一次会多出大量新卡片，省去这些卡片的逐项淡入。
            if (zoom && card == null) continue;
            Rect from = card == null ? null : card.bounds;
            if (from != null && from.left == child.getLeft() && from.top == child.getTop()
                    && from.right == child.getRight() && from.bottom == child.getBottom()) continue;
            move(child, from);
        }
        if (reflow) return;
        // 空列表隐藏网格后，最后一张卡片在刷新容器内淡出。
        ViewGroup host = grid.isShown() ? grid
                : grid.getParent() instanceof PullRefresh pull ? pull : body;
        for (Card card : before.values()) fade(host, card, host == grid ? 0 : grid.getTop());
    }

    private static void move(View child, Rect from) {
        if (child.getWidth() == 0 || child.getHeight() == 0) return;
        AnimationSet set = new AnimationSet(true);
        if (from == null) {
            set.addAnimation(new AlphaAnimation(0, 1));
            set.addAnimation(new ScaleAnimation(.95f, 1, .95f, 1,
                    child.getWidth() / 2f, child.getHeight() / 2f));
            set.setStartOffset(55);
        } else {
            // 重排时新旧格子的宽高比可能不同，保持等比并对齐两个中心。
            float scale = Math.min((float) from.width() / child.getWidth(),
                    (float) from.height() / child.getHeight());
            set.addAnimation(new ScaleAnimation(scale, 1, scale, 1,
                    child.getWidth() * .5f, child.getHeight() * .5f));
            set.addAnimation(new TranslateAnimation(from.exactCenterX() - child.getLeft() - child.getWidth() * .5f, 0,
                    from.exactCenterY() - child.getTop() - child.getHeight() * .5f, 0));
        }
        set.setDuration(from == null ? 145 : 210);
        set.setInterpolator(PageMotion.EASE);
        child.startAnimation(set);
    }

    private static void fade(ViewGroup host, Card card, int offset) {
        View ghost = new View(host.getContext()) {
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                if (canvas.isHardwareAccelerated()) canvas.drawRenderNode(card.node);
            }
        };
        Rect r = card.bounds;
        ghost.layout(r.left, r.top + offset, r.right, r.bottom + offset);
        host.getOverlay().add(ghost);
        ghost.animate().alpha(0).scaleX(.88f).scaleY(.88f).setDuration(140)
                .withEndAction(() -> host.getOverlay().remove(ghost)).start();
    }
}
