package io.todu.spicture;

import android.animation.ValueAnimator;
import android.os.Bundle;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.EnumMap;

/** 窄屏把浏览选项放在首页，宽屏保留分类栏，只替换右侧内容。 */
final class SettingsPage {
    private enum Section {
        BROWSE("照片与备份", R.drawable.ic_photos),
        VIDEO("视频播放", R.drawable.ic_video_settings),
        PRIVACY("隐私与权限", R.drawable.ic_lock),
        NETWORK("网络", R.drawable.ic_cloud),
        STORAGE("存储与缓存", R.drawable.ic_folder),
        ABOUT("关于 S Picture", R.drawable.ic_info);

        final String title;
        final int icon;

        Section(String title, int icon) {
            this.title = title;
            this.icon = icon;
        }
    }

    private final Gallery g;
    private final SettingsOptions options;
    private final AboutPage about;
    private final EnumMap<Section, TextView> categories = new EnumMap<>(Section.class);
    private final Bundle offsets = new Bundle();
    private Section section = Section.BROWSE;
    private boolean split;
    private FrameLayout pane;
    private ScrollView list, menu;
    private View outgoing;

    SettingsPage(Gallery gallery) {
        g = gallery;
        options = new SettingsOptions(g);
        about = new AboutPage(g);
    }

    void save(Bundle state) {
        remember();
        state.putString("settingsSection", section.name());
        state.putBundle("settingsOffsets", new Bundle(offsets));
        state.putBoolean("settingsComponents", about.expanded);
    }

    void restore(Bundle state) {
        if (state == null) return;
        for (Section item : Section.values())
            if (item.name().equals(state.getString("settingsSection"))) section = item;
        Bundle saved = state.getBundle("settingsOffsets");
        if (saved != null) offsets.putAll(saved);
        about.expanded = state.getBoolean("settingsComponents");
    }

    // 分栏时只滚动当前设置内容，保留左侧分类的位置。
    void scrollToTop() {
        if (list != null) list.smoothScrollTo(0, 0);
    }

    private void remember() {
        if (list != null && list.isLaidOut()) offsets.putInt(section.name(), list.getScrollY());
        if (menu != null && menu.isLaidOut()) offsets.putInt("menu", menu.getScrollY());
    }

    // 折叠与权限回调会重建外层容器。离开设置时才清空浏览层级。
    void detach(boolean leaving) {
        if (pane == null) return;
        remember();
        finishMotion();
        categories.clear();
        pane = null;
        list = menu = null;
        if (leaving) {
            section = Section.BROWSE;
            offsets.clear();
            about.expanded = false;
        }
    }

    void attach(LinearLayout body) {
        int available = g.width() - (g.wide() ? 72 : 0);
        float scale = Math.max(1f, g.getResources().getConfiguration().fontScale);
        int navigation = Math.min(280, Math.max(Math.round(204 * scale), available / 3));
        split = available >= navigation + Math.round(344 * scale);
        LinearLayout shell = g.box(false);
        g.flex(body, shell);
        if (split) {
            var left = g.box(true);
            shell.addView(left, g.dp(navigation), -1);
            left.addView(g.scrollableHeader("设置", null, () -> {
                if (menu != null) menu.smoothScrollTo(0, 0);
            }), -1, g.dp(Screen.PAGE_HEADER));
            var block = g.box(true);
            block.setPadding(g.dp(16), g.dp(4), g.dp(6), g.dp(16));
            menu = scroll(left, block, "menu");
            for (Section item : Section.values()) {
                TextView label = g.label(item.title, Screen.BODY, false);
                g.menuIcon(label, g.menuDrawable(item.icon), false);
                label.setMinHeight(g.dp(54));
                g.pad(label, 14, 10);
                g.feedback(label);
                g.selectable(label);
                g.taps.bind(label, v -> select(item));
                block.addView(label, -1, -2);
                categories.put(item, label);
            }
        }
        pane = new FrameLayout(g);
        g.flex(shell, pane);
        show(0);
        g.reveal(shell);
    }

    private ScrollView scroll(LinearLayout parent, LinearLayout block, String key) {
        var scroll = new ScrollView(g);
        g.flex(parent, scroll);
        scroll.addView(block);
        int y = offsets.getInt(key);
        if (y > 0) androidx.core.view.OneShotPreDrawListener.add(scroll, () -> scroll.scrollTo(0, y));
        return scroll;
    }

    boolean back() {
        if (split || section == Section.BROWSE) return false;
        select(Section.BROWSE);
        return true;
    }

    private void select(Section next) {
        if (section == next || pane == null) return;
        remember();
        int direction = next.ordinal() > section.ordinal() ? 1 : -1;
        section = next;
        show(direction);
    }

    private void show(int direction) {
        finishMotion();
        View old = pane.getChildAt(0);
        var page = g.box(true);
        boolean home = !split && section == Section.BROWSE;
        String title = home ? "设置" : section.title;
        page.setAccessibilityPaneTitle(title);
        page.addView(g.scrollableHeader(title, home || split ? null : this::back, this::scrollToTop),
                -1, g.dp(Screen.PAGE_HEADER));
        var block = g.box(true);
        block.setPadding(g.dp(Screen.GUTTER), g.dp(4), g.dp(Screen.GUTTER), g.dp(12));
        list = scroll(page, block, section.name());
        switch (section) {
            case BROWSE -> {
                var backup = new BackupCard(g, options);
                var bounds = new LinearLayout.LayoutParams(-1, -2);
                bounds.bottomMargin = g.dp(14);
                block.addView(backup, bounds);
                options.browsing(options.card(block));
                if (home) links(block);
            }
            case VIDEO -> options.playback(block);
            case PRIVACY -> options.privacy(block);
            case NETWORK -> options.network(block);
            case STORAGE -> options.storage(block);
            case ABOUT -> about.attach(block);
        }
        if (split) markCategory();
        if (old != null) pane.removeView(old);
        pane.addView(page, -1, -1);
        if (section == Section.PRIVACY) refreshPermissions();
        if (old != null && pane.getWidth() > 0 && ValueAnimator.areAnimatorsEnabled())
            transition(old, page, direction);
    }

    private void links(LinearLayout block) {
        var card = options.card(block);
        for (Section item : Section.values()) {
            if (item == Section.BROWSE) continue;
            String value = switch (item) {
                case STORAGE -> options.cacheLabel();
                case ABOUT -> BuildConfig.VERSION_NAME;
                default -> "";
            };
            var detail = options.option(card, item.title, value, item.icon);
            if (item == Section.STORAGE) detail.setTag(CacheCleanup.class);
            g.taps.bind((View) detail.getParent(), v -> select(item));
        }
    }

    private void markCategory() {
        categories.forEach((item, label) -> {
            boolean selected = item == section;
            if (label.isSelected() == selected) return;
            label.setSelected(selected);
            label.setTextColor(selected ? Screen.BLUE : Screen.INK);
            label.setBackground(selected ? g.shape(Screen.ACTIVE, 14) : null);
        });
    }

    void refreshPermissions() {
        if (section != Section.PRIVACY || pane == null) return;
        TextView permission = pane.findViewWithTag(MediaAccess.class);
        if (permission != null) permission.setText(options.accessLabel());
        MediaManagement.refresh(g);
        TextView files = pane.findViewWithTag(FileAccess.class);
        if (files != null) files.setText(FileAccess.status());
    }

    // 旧页只参与绘制，不再接收点击。快速切换时先清理上一轮过渡。
    private void transition(View old, View page, int direction) {
        FrameLayout host = pane;
        outgoing = old;
        host.getOverlay().add(old);
        int sign = host.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -direction : direction;
        var easing = new DecelerateInterpolator(1.4f);
        // 单栏两页沿同一边界进出。双栏先淡出旧内容，再让新内容轻移入场。
        int travel = sign * (split ? g.dp(18) : host.getWidth());
        page.setTranslationX(travel);
        page.setAlpha(split ? 0f : 1f);
        page.animate().translationX(0).alpha(1).setStartDelay(split ? 75 : 0)
                .setDuration(split ? 145 : 255).setInterpolator(easing).start();
        old.animate().translationX(-travel).alpha(split ? 0f : 1f)
                .setStartDelay(0).setDuration(split ? 75 : 255)
                .setInterpolator(easing).withEndAction(() -> {
                    host.getOverlay().remove(old);
                    if (outgoing == old) outgoing = null;
                }).start();
    }

    private void finishMotion() {
        if (pane == null) return;
        if (outgoing != null) {
            outgoing.animate().cancel();
            pane.getOverlay().remove(outgoing);
            outgoing = null;
        }
        View current = pane.getChildAt(0);
        if (current == null) return;
        current.animate().cancel();
        current.animate().setStartDelay(0);
        current.setAlpha(1);
        current.setTranslationX(0);
    }
}
