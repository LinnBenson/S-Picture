package io.todu.spicture;

import static android.view.Gravity.CENTER;

import android.view.*;
import android.widget.*;

/** 选择模式使用固定操作区，避免覆盖网格内容。 */
final class SelectionBar {
    private final Gallery g;
    private final TextView count, all;
    private final LinearLayout actions;
    private final ImageView favorite;

    private final LinearLayout body, header;
    private final View navigation;
    private final boolean inline;

    SelectionBar(Gallery g, LinearLayout body, View navigation, boolean inline) {
        this.g = g;
        this.body = body;
        this.navigation = navigation;
        this.inline = inline;
        header = g.box(false);
        g.pad(header, 8, 0);
        header.addView(command("取消", g::finishSelection), g.dp(64), g.dp(48));
        count = g.label("", 17, true);
        count.setGravity(CENTER);
        count.setSingleLine();
        count.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        g.flex(header, count);
        all =
                command(
                        "",
                        () -> {
                            g.selection.toggleAll(g.photos);
                            update();
                            var adapter = g.grid.getAdapter();
                            adapter.notifyItemRangeChanged(
                                    0, adapter.getItemCount(), Selection.class);
                        });
        header.addView(all, g.dp(76), g.dp(48));
        // 保留原标题和日期栏占用的高度，折叠屏侧栏保留宽度，网格不换列。
        int headerHeight = 0;
        if (inline) {
            for (int i = 0; i < body.getChildCount() - 1; i++) {
                View child = body.getChildAt(i);
                headerHeight += child.getHeight();
                child.setVisibility(View.GONE);
            }
            if (navigation != null) navigation.setVisibility(g.wide() ? View.INVISIBLE : View.GONE);
        }
        body.addView(header, 0, new LinearLayout.LayoutParams(-1, Math.max(g.dp(56), headerHeight)));

        actions = g.box(false);
        actions.setBackgroundColor(android.graphics.Color.WHITE);
        g.pad(actions, Screen.GUTTER - 8, 0);
        if (g.vault.open()) {
            favorite = null;
            g.iconAction(actions, R.drawable.ic_restore, "解除加密并还原",
                    () -> g.vault.transfer(g.selection.snapshot()));
        } else if (g.album != null && g.album.startsWith("net:")) {
            favorite = null;
            shareOrEncrypt(() -> new RemoteBatch(g).start());
            g.iconAction(actions, R.drawable.ic_copy, "复制到相册", () -> transfer(false));
            g.iconAction(actions, R.drawable.ic_move, "移动到相册", () -> transfer(true));
            var erase = g.iconAction(actions, R.drawable.ic_trash, "删除服务器文件",
                    () -> g.net.confirmDelete(g.selection.snapshot()));
            g.tint(erase, Screen.DANGER);
        } else if ("已删除".equals(g.album)) {
            favorite = null;
            g.iconAction(actions, R.drawable.ic_restore, "恢复", g.batch::restore);
            var erase =
                    g.iconAction(
                            actions,
                            R.drawable.ic_trash,
                            "彻底删除",
                            () -> g.deletion.selected(g.selection.snapshot()));
            g.tint(erase, Screen.DANGER);
        } else {
            shareOrEncrypt(g.batch::share);
            g.iconAction(actions, R.drawable.ic_copy, "复制到相册", () -> transfer(false));
            g.iconAction(actions, R.drawable.ic_move, "移动到相册", () -> transfer(true));
            favorite =
                    g.iconAction(actions, R.drawable.ic_heart, "收藏", () -> g.batch.request(false));
            g.iconAction(actions, R.drawable.ic_trash, "删除", () -> g.batch.request(true));
        }
        int actionHeight = navigation != null && !g.wide() ? navigation.getHeight() : g.dp(60);
        body.addView(actions, -1, actionHeight);
        update();
    }

    boolean restore() {
        if (!inline) return false;
        body.removeView(header);
        body.removeView(actions);
        for (int i = 0; i < body.getChildCount() - 1; i++)
            body.getChildAt(i).setVisibility(View.VISIBLE);
        if (navigation != null) navigation.setVisibility(View.VISIBLE);
        return true;
    }

    private void shareOrEncrypt(Runnable share) {
        if (g.security.enabled())
            g.iconAction(actions, R.drawable.ic_lock, "添加到加密相册",
                    () -> g.vault.transfer(g.selection.snapshot()));
        else g.iconAction(actions, R.drawable.ic_share, "分享", share);
    }

    private void transfer(boolean move) {
        var items = g.selection.snapshot();
        if (!items.isEmpty()) new Actions(g, items.get(0)).chooseDestination(items, move);
    }

    private TextView command(String title, Runnable action) {
        var text = g.label(title, 15, true);
        text.setTextColor(Screen.BLUE);
        text.setGravity(CENTER);
        g.feedback(text);
        g.taps.bind(text, v -> action.run());
        return text;
    }

    void update() {
        int n = g.selection.size();
        count.setText(n == 1 ? g.selection.snapshot().get(0).name : g.getString(R.string.selected_count, n));
        all.setText(n == g.photos.size() ? "取消全选" : "全选");
        if (favorite != null) g.bindFavorite(favorite, g.selection.allFavorite());
        actions.setAlpha(n == 0 ? .4f : 1f);
        for (int i = 0; i < actions.getChildCount(); i++) actions.getChildAt(i).setEnabled(n > 0);
    }
}
