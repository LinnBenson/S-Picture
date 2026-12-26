package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.view.*;

import androidx.recyclerview.widget.*;

import org.json.JSONArray;

import java.util.*;

/** 拖动相册信息区调整顺序，长按封面仍可进行相册操作。 */
final class AlbumDrag extends ItemTouchHelper.SimpleCallback {
    private static final String ORDER = "manualAlbums";
    private static final String MORE_ORDER = "manualMoreAlbums";

    // 拖动结束时页面可能已切换，按原适配器所属的列表保存。
    private static String orderKey(Tiles tiles) {
        return tiles.hiddenOnly ? MORE_ORDER : ORDER;
    }
    private final Tiles tiles;
    private boolean changed, canceled;
    private int origin = -1;
    private Tiles.Item moving;
    private int gripX, gripY, lastX, lastY;
    private final int inset, step;

    // 记录按下点相对整张卡片的位置，不截获点击和列表滚动。
    void trackGrip(Tiles.Holder holder, View lines) {
        lines.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && moving == null) {
                gripX = holder.tile.getLeft() + view.getLeft() + Math.round(event.getX());
                gripY = holder.tile.getTop() + view.getTop() + Math.round(event.getY());
            }
            return false;
        });
    }

    private final RecyclerView.OnScrollListener scroll = new RecyclerView.OnScrollListener() {
        @Override
        public void onScrolled(RecyclerView list, int dx, int dy) {
            // 边缘自动滚动时，手指静止也能继续换位。
            if (moving != null) lastY -= dy;
        }
    };

    void attach(RecyclerView grid) {
        grid.addOnScrollListener(scroll);
    }

    void detach(RecyclerView grid) {
        grid.removeOnScrollListener(scroll);
    }

    // 普通滑动留给列表和下拉刷新，长按封面下方的信息区后才把手势交给拖动助手。
    boolean start(Tiles.Holder holder, ItemTouchHelper helper) {
        if (moving != null || !movable(holder) || holder.itemView.getParent() != tiles.g.grid)
            return false;
        helper.startDrag(holder);
        return moving != null;
    }

    void cancel() {
        if (moving != null) canceled = true;
    }

    AlbumDrag(Tiles tiles) {
        super(
                ItemTouchHelper.UP
                        | ItemTouchHelper.DOWN
                        | ItemTouchHelper.LEFT
                        | ItemTouchHelper.RIGHT,
                0);
        this.tiles = tiles;
        inset = tiles.g.dp(6);
        step = tiles.g.dp(18);
    }

    void moveByMenu(int pos) {
        if (pos < 0 || pos >= tiles.movableCount) return;
        String key = tiles.rows.get(pos).key();
        tiles.g.choose(
                tr(R.string.ui_move_album),
                new String[] {tr(R.string.ui_move_first), tr(R.string.ui_move_last)},
                tiles.g.menuIcons(R.drawable.ic_sort, R.drawable.ic_arrow_down),
                choice -> {
                    int target = choice == 0 ? 0 : tiles.movableCount - 1;
                    if (tiles.g.grid == null || tiles.g.grid.getAdapter() != tiles) return;
                    if (pos == target || !tiles.rows.get(pos).key().equals(key)) return;
                    tiles.rows.add(target, tiles.rows.remove(pos));
                    tiles.notifyItemMoved(pos, target);
                    save();
                    tiles.g.grid.scrollToPosition(target);
                });
    }

    static void rememberInitial(Gallery g) {
        if (!(g.grid.getAdapter() instanceof Tiles items) || !items.albums
                || g.search.filtering() || g.prefs.contains(orderKey(items))) return;
        JSONArray keys = new JSONArray();
        for (var item : items.movableRows()) keys.put(item.key());
        g.prefs.edit().putString(orderKey(items), keys.toString()).apply();
    }

    private static List<String> savedKeys(Gallery g, String order) {
        var keys = new LinkedHashSet<String>();
        try {
            JSONArray saved = new JSONArray(g.prefs.getString(order, "[]"));
            for (int i = 0; i < saved.length(); i++) {
                String key = saved.getString(i);
                if (key.equals("已删除") || key.equals("更多")) continue;
                // 网络相册由用户显式删除。本地相册可能因权限变化或暂时为空而消失。
                if (!key.startsWith("net:") || g.prefs.contains(key)) keys.add(key);
            }
        } catch (org.json.JSONException invalid) {
            keys.clear();
        }
        return new ArrayList<>(keys);
    }

    static void restore(Tiles tiles) {
        var saved = savedKeys(tiles.g, orderKey(tiles));
        Map<String, Integer> rank = new HashMap<>();
        for (String key : saved) rank.put(key, rank.size());
        // 首次出现即固定位置。下一次刷新不再受名称、媒体时间和网络连接状态干扰。
        for (var item : tiles.movableRows()) {
            if (rank.containsKey(item.key())) continue;
            rank.put(item.key(), saved.size());
            saved.add(item.key());
        }
        tiles.movableRows().sort(Comparator.comparingInt(item -> rank.get(item.key())));
        store(tiles, saved);
    }

    static void forgetNetwork(Gallery g, String key) {
        var edit =
                g.prefs.edit().remove(key).remove("latest:" + key).remove("hide:" + key)
                        .remove("albumName:" + key).remove("albumDefault:" + key)
                        .remove(DirectoryScan.preference(key))
                        .remove(SavedConnection.PREFIX + key).remove(AlbumCovers.slot(key));
        NetworkLearning.forget(g, key);
        NetworkLogin.forget(edit, key);
        AlbumSource.forget(edit, key);
        for (String order : List.of(ORDER, MORE_ORDER)) {
            if (!g.prefs.contains(order)) continue;
            var saved = savedKeys(g, order);
            saved.remove(key);
            edit.putString(order, new JSONArray(saved).toString());
        }
        edit.apply();
    }

    private static void store(Tiles tiles, List<String> keys) {
        String order = orderKey(tiles);
        String value = new JSONArray(keys).toString();
        if (!value.equals(tiles.g.prefs.getString(order, null)))
            tiles.g.prefs.edit().putString(order, value).apply();
    }

    @Override
    public boolean isLongPressDragEnabled() {
        return false;
    }

    @Override
    public void onSwiped(RecyclerView.ViewHolder holder, int direction) {}

    private boolean movable(RecyclerView.ViewHolder holder) {
        int position = holder.getBindingAdapterPosition();
        return position >= 0 && position < tiles.movableCount;
    }

    @Override
    public int getDragDirs(RecyclerView list, RecyclerView.ViewHolder holder) {
        return movable(holder) ? super.getDragDirs(list, holder) : 0;
    }

    @Override
    public boolean canDropOver(
            RecyclerView list, RecyclerView.ViewHolder current, RecyclerView.ViewHolder target) {
        return movable(current) && movable(target);
    }

    @Override
    public float getMoveThreshold(RecyclerView.ViewHolder holder) {
        // 以固定距离启动落点检查，避免长图必须拖出半张封面。
        View card = holder.itemView;
        return (float) inset / Math.max(1, Math.max(card.getWidth(), card.getHeight()));
    }

    @Override
    public RecyclerView.ViewHolder chooseDropTarget(
            RecyclerView.ViewHolder selected, List<RecyclerView.ViewHolder> targets, int x, int y) {
        int px = x + gripX, py = y + gripY;
        // 换位后瀑布流会重新分列，手指停在原处时不要再次触发。
        if (Math.abs(px - lastX) < step && Math.abs(py - lastY) < step) return null;
        for (var target : targets) {
            if (!movable(target)) continue;
            View cell = target.itemView;
            if (px < cell.getLeft() + inset || px >= cell.getRight() - inset
                    || py < cell.getTop() + inset || py >= cell.getBottom() - inset) continue;
            lastX = px;
            lastY = py;
            return target;
        }
        return null;
    }

    @Override
    public void onMoved(RecyclerView list, RecyclerView.ViewHolder from, int oldPosition,
            RecyclerView.ViewHolder to, int newPosition, int x, int y) {
        // 仅由拖动助手的边缘滚动推进列表，避免强制对齐露出一部分的长封面。
    }

    @Override
    public int interpolateOutOfBoundsScroll(RecyclerView list, int size, int overflow,
            int viewport, long elapsed) {
        // 上缘以手指而非长图顶端为准，越靠近边缘滚动越快。
        int edge = tiles.g.dp(64);
        int distance = overflow < 0 ? edge - gripY - overflow : edge + overflow - (size - gripY);
        if (distance <= 0) return 0;
        float speed = Math.min(1f, (float) distance / edge);
        float ramp = Math.min(1f, .25f + elapsed / 600f);
        return Integer.signum(overflow) * Math.max(1, Math.round(tiles.g.dp(10) * speed * ramp));
    }

    @Override
    public boolean onMove(
            RecyclerView list, RecyclerView.ViewHolder from, RecyclerView.ViewHolder to) {
        int a = from.getBindingAdapterPosition(), b = to.getBindingAdapterPosition();
        if (a == b || !canDropOver(list, from, to)) return false;
        tiles.rows.add(b, tiles.rows.remove(a));
        tiles.notifyItemMoved(a, b);
        changed = true;
        return true;
    }

    @Override
    public void onSelectedChanged(RecyclerView.ViewHolder holder, int state) {
        super.onSelectedChanged(holder, state);
        if (state == ItemTouchHelper.ACTION_STATE_DRAG && holder != null) {
            origin = holder.getBindingAdapterPosition();
            if (!movable(holder)) return;
            moving = tiles.rows.get(origin);
            lastX = holder.itemView.getLeft() + gripX;
            lastY = holder.itemView.getTop() + gripY;
            canceled = false;
            holder.itemView.setTranslationZ(tiles.g.dp(8));
            tiles.g.taps.hold(holder.itemView);
            holder.itemView.animate().scaleX(1.015f).scaleY(1.015f).setDuration(120).start();
        }
        if (state != ItemTouchHelper.ACTION_STATE_IDLE || moving == null) return;
        if (tiles.g.grid == null || tiles.g.grid.getAdapter() != tiles) canceled = true;
        if (changed && canceled) {
            int from = tiles.rows.indexOf(moving);
            if (from >= 0 && from != origin) {
                tiles.rows.add(origin, tiles.rows.remove(from));
                tiles.notifyItemMoved(from, origin);
            }
            changed = false;
        } else if (changed) save();
        moving = null;
        origin = -1;
    }

    private void save() {
        // 仅替换当前可见相册的槽位，保留隐藏、暂不可读以及条件入口的位置。
        var saved = savedKeys(tiles.g, orderKey(tiles));
        var visible = new LinkedHashSet<String>();
        for (var item : tiles.movableRows()) visible.add(item.key());
        var order = visible.iterator();
        for (int i = 0; i < saved.size(); i++) {
            if (visible.contains(saved.get(i))) saved.set(i, order.next());
        }
        while (order.hasNext()) saved.add(order.next());
        store(tiles, saved);
        changed = false;
    }

    @Override
    public void clearView(RecyclerView list, RecyclerView.ViewHolder holder) {
        super.clearView(list, holder);
        holder.itemView
                .animate()
                .scaleX(1)
                .scaleY(1)
                .translationZ(0)
                .setInterpolator(new android.view.animation.OvershootInterpolator(.7f))
                .setDuration(180)
                .start();
    }
}
