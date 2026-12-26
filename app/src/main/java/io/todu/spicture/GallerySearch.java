package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.animation.ValueAnimator;
import android.os.Parcelable;
import android.view.*;
import android.widget.*;
import java.util.*;

/** 只过滤当前页已获准展示的内容。完整目录由相册持有，过滤结果只供浏览和选择。 */
final class GallerySearch {
    private final Gallery g;
    private SearchField field;
    private ImageView action;
    private LinearLayout slot;
    private int inlineWidth;
    private SearchEmpty empty;
    private String scope, text = "", query = "";
    private boolean expanded;
    private Parcelable position;
    private List<Media> source;
    private boolean refocus;
    private int deferredRevision = -1;
    private volatile int revision;
    private final Runnable pending = this::filter;

    GallerySearch(Gallery gallery) {
        g = gallery;
    }

    boolean homeField() {
        return !g.tab && g.flow && action == null && !g.selection.active;
    }

    // 只计算与网格同层的首页搜索框，标题栏内的搜索框不占用索引区域。
    int visibleHomeHeight(View grid) {
        if (field == null || field.getParent() != grid.getParent() || field.getVisibility() != View.VISIBLE)
            return 0;
        return Math.max(0, Math.round(field.getY()) + field.getHeight());
    }

    boolean filtering() {
        return !query.isEmpty();
    }

    boolean active() {
        return expanded || filtering() || !text.isEmpty() || field != null && field.hasFocus();
    }

    boolean matches(String name) {
        return contains(name, query);
    }

    static boolean contains(String name, String key) {
        if (key.isEmpty()) return true;
        if (name == null) return false;
        for (int i = 0; i <= name.length() - key.length(); i++)
            if (name.regionMatches(true, i, key, 0, key.length())) return true;
        return false;
    }

    void page(boolean settings) {
        String next = settings ? "settings" : !g.tab ? (g.flow ? "recent" : "timeline") : g.album == null
                ? "albums:" + g.inMore : "album:" + g.album + "\n" + g.net.folders.path();
        revision++;
        g.root.removeCallbacks(pending);
        source = null;
        refocus = next.equals(scope) && field != null && field.input.hasFocus();
        if (!next.equals(scope)) {
            dismiss();
            text = "";
            expanded = false;
            position = null;
            scope = next;
        }
        query = text.trim();
        field = null;
        slot = null;
        action = null;
        empty = null;
    }

    // 先为完整标题、切换按钮和两侧间距留位，折叠或调整字号后重新计算。
    void homeAction(LinearLayout body, LinearLayout top) {
        var title = (TextView) top.getChildAt(0);
        int titleWidth = (int) Math.ceil(title.getPaint().measureText(title.getText().toString()));
        int available = g.dp(g.width() - ViewModes.SWITCH_WIDTH - 16) - titleWidth
                - top.getPaddingLeft() - top.getPaddingRight()
                - g.root.getPaddingLeft() - g.root.getPaddingRight();
        if (available < g.dp(220)) {
            expanded = false;
            return;
        }
        if (!text.isEmpty() || refocus) expanded = true;
        action(body, top, Math.min(available, g.dp(360)));
        ViewModes.styleSearch(g, action);
    }

    void action(LinearLayout body, LinearLayout top) {
        action(body, top, g.wide() ? g.dp(Math.min(360, g.width() - 380)) : 0);
    }

    private void action(LinearLayout body, LinearLayout top, int width) {
        inlineWidth = width;
        action = g.button(R.drawable.ic_search, tr(R.string.search_action), () -> {
            if (expanded) close();
            else {
                expand(true);
                field.focus();
            }
        });
        top.addView(action, g.dp(48), g.dp(ViewModes.CONTROL_HEIGHT));
        if (inlineWidth > 0) {
            slot = g.box(false);
            var params = new LinearLayout.LayoutParams(0, g.dp(ViewModes.CONTROL_HEIGHT));
            if (!g.tab) params.setMarginEnd(g.dp(ViewModes.CONTROL_GAP));
            top.addView(slot, params);
        } else {
            slot = g.box(false);
            slot.setPadding(g.dp(16), 0, g.dp(16), 0);
            body.addView(slot, -1, 0);
        }
        if (expanded) expand(false);
    }

    // 宽屏在原按钮位置向左展开，窄屏在标题下留出一行。输入时不重建页面。
    private void expand(boolean animate) {
        expanded = true;
        field = new SearchField(g, text, inlineWidth <= 0);
        slot.addView(field, -1, -1);
        if (inlineWidth > 0) {
            action.setVisibility(View.GONE);
            int width = inlineWidth;
            slot.getLayoutParams().width = width;
            if (animate) {
                var target = slot;
                var animation = ValueAnimator.ofInt(g.dp(48), width);
                animation.setDuration(200);
                animation.addUpdateListener(a -> {
                    if (target != slot || !expanded) return;
                    target.getLayoutParams().width = (int) a.getAnimatedValue();
                    target.requestLayout();
                });
                animation.start();
            }
        } else {
            g.tint(action, Screen.BLUE);
            slot.getLayoutParams().height = g.dp(ViewModes.ROW_HEIGHT);
            if (animate) {
                field.setAlpha(0);
                field.setTranslationY(-g.dp(7));
                field.animate().alpha(1).translationY(0).setDuration(180).start();
            }
        }
        slot.requestLayout();
    }

    void attach(FrameLayout parent, Tiles tiles) {
        if (homeField()) {
            field = new SearchField(g, text, true);
            field.follow(g.grid, parent);
        }
        if (refocus && field != null) field.focus();
        showEmpty(tiles);
    }

    // 仅在首次无匹配时创建缺省页，连续输入未命中时不重复播放入场动画。
    private void showEmpty(Tiles tiles) {
        if (!filtering() || tiles.getItemCount() != 0) {
            if (empty != null) empty.setVisibility(View.GONE);
            return;
        }
        if (empty == null) {
            if (!(g.grid.getParent() instanceof FrameLayout parent)) return;
            empty = new SearchEmpty(g, () -> {
                if (field == null) return;
                field.input.setText("");
                field.focus();
            });
            var params = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
            if (homeField()) params.topMargin = g.dp(ViewModes.ROW_HEIGHT);
            parent.addView(empty, params);
        }
        empty.reveal();
    }

    void selecting(boolean active) {
        dismiss();
        if (field != null && !g.tab) field.setVisibility(active ? View.INVISIBLE : View.VISIBLE);
    }

    // 媒体库或网络目录变化时丢弃旧查询任务，并用完整列表重新匹配。
    boolean refreshed(List<Media> all) {
        if (!filtering() && text.trim().isEmpty()) return false;
        source = all;
        revision++;
        g.root.removeCallbacks(pending);
        if (g.grid.getVisibility() == View.GONE) g.render();
        else filter();
        return true;
    }

    void dismiss() {
        if (field != null) field.dismiss();
    }

    void close() {
        dismiss();
        text = "";
        revision++;
        g.root.removeCallbacks(pending);
        expanded = false;
        if (field != null && field.input.length() > 0) field.input.setText("");
        g.root.removeCallbacks(pending);
        if (filtering()) apply("", null);
        if (slot != null) {
            slot.removeAllViews();
            field = null;
            if (inlineWidth > 0) slot.getLayoutParams().width = 0;
            else slot.getLayoutParams().height = 0;
            action.setVisibility(View.VISIBLE);
            g.tint(action, g.tab ? Screen.INK : Screen.MUTED);
            slot.requestLayout();
        }
    }

    void changed(SearchField source, String value) {
        if (field != source) return;
        text = value;
        revision++;
        g.root.removeCallbacks(pending);
        if (!query.equals(text.trim())) g.root.postDelayed(pending, text.isEmpty() ? 0 : 125);
    }

    // 详情和多选依赖当前列表下标，退出后再重新执行被打断的查询。
    void resumePending() {
        if (deferredRevision != revision || g.viewer != null || g.selection.active) return;
        deferredRevision = -1;
        source = null;
        g.root.post(pending);
    }

    private boolean blocked() {
        if (g.viewer == null && !g.selection.active) return false;
        deferredRevision = revision;
        return true;
    }

    private void filter() {
        if (g.isDestroyed() || blocked()) return;
        String key = text.trim();
        if (key.isEmpty() || g.tab && g.album == null) {
            apply(key, null);
            return;
        }
        int token = revision;
        if (source == null) source = filtering() ? g.visibleMedia() : new ArrayList<>(g.photos);
        var snapshot = source;
        g.io.execute(() -> {
            var results = new ArrayList<Media>();
            for (var item : snapshot) {
                if (token != revision) return;
                if (contains(item.name, key)) results.add(item);
            }
            g.runOnUiThread(() -> {
                if (token == revision && !g.isDestroyed() && !blocked())
                    apply(key, results);
            });
        });
    }

    // 输入期间复用当前网格，只有切换时间线、相册卡片或目录结构时才更换适配器。
    private void apply(String key, List<Media> results) {
        var list = g.grid;
        if (list == null || !(list.getAdapter() instanceof Tiles old)) return;
        list.stopScroll();
        boolean previous = filtering();
        if (!previous) position = list.getLayoutManager().onSaveInstanceState();
        query = key;
        if (list.getVisibility() == View.GONE) {
            g.render();
            return;
        }
        var next = results == null ? g.visibleMedia() : results;
        if (!filtering()) source = null;
        Tiles tiles = old;
        if (!previous || !filtering() || !g.net.folders.children.isEmpty() || !old.updateWaterfall(next)) {
            old.suspendVisible();
            list.setLayoutManager(null);
            list.setAdapter(null);
            list.getRecycledViewPool().clear();
            g.photos = next;
            tiles = new Tiles(g);
            tiles.attach(list);
        }
        if (!filtering() && position != null) {
            list.getLayoutManager().onRestoreInstanceState(position);
            position = null;
        } else list.scrollToPosition(0);
        showEmpty(tiles);
        list.setAlpha(.78f);
        list.animate().alpha(1).setDuration(155).start();
        if (!filtering() && g.album != null && g.album.startsWith("net:")) {
            g.albums.put(g.album, g.photos);
            g.net.resumeScan();
        }
    }
}
