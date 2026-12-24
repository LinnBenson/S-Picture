package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;
import static io.todu.spicture.AlbumOrder.*;

import android.view.View;
import android.widget.*;

/** 标题图标同时标明排序字段和方向，两个箭头均可直接点选。 */
final class SortMenu {
    private final Gallery g;
    private final String album;
    private final AlbumOrder current;
    private final AppSheet dialog;

    static ImageView button(Gallery g) {
        var order = AlbumOrder.current(g, g.album);
        String label = tr(order.title) + (order == MANUAL ? "" : order.ascending ? tr(R.string.ui_ascending) : tr(R.string.ui_descending));
        return g.button(order.icon, label, () -> show(g, g.album));
    }

    static void show(Gallery g, String album) {
        new SortMenu(g, album).present();
    }

    private SortMenu(Gallery g, String album) {
        this.g = g;
        this.album = album;
        current = AlbumOrder.current(g, album);
        dialog = g.sheet();
    }

    private void present() {
        var panel = g.sheetBody(dialog, album == null ? tr(R.string.ui_album_order) : tr(R.string.ui_sort_by));
        var body = SheetMenu.group(g, panel);
        row(body, OLDEST, NEWEST, NEWEST);
        row(body, NAME_ASC, NAME_DESC, NAME_ASC);
        if (album == null) manualRow(body);
        g.showScrollable(dialog, panel);
    }

    private void manualRow(LinearLayout body) {
        boolean active = current == MANUAL;
        var line = g.box(false);
        g.pad(line, 16, 4);
        line.setGravity(CENTER_VERTICAL);
        line.setSelected(active);
        g.feedback(line);
        g.taps.bind(line, v -> select(MANUAL));
        var label = g.label(tr(MANUAL.title), Screen.BODY, active);
        g.menuIcon(label, g.menuDrawable(MANUAL.icon), false);
        label.setGravity(CENTER_VERTICAL);
        if (active) label.setTextColor(Screen.BLUE);
        g.flex(line, label);
        var grip = new ImageView(g);
        g.icon(grip, R.drawable.ic_check);
        grip.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        g.pad(grip, 12, 12);
        g.tint(grip, active ? Screen.BLUE : Screen.MUTED);
        if (active) grip.setBackground(g.shape(Screen.ACTIVE, 16));
        line.addView(grip, g.dp(48), g.dp(48));
        body.addView(line);
    }

    private void row(LinearLayout body, AlbumOrder up, AlbumOrder down, AlbumOrder initial) {
        var line = g.box(false);
        g.pad(line, 16, 4);
        line.setGravity(CENTER_VERTICAL);
        boolean active = current == up || current == down;
        var label = g.label(tr(up.title), Screen.BODY, active);
        g.menuIcon(label, g.menuDrawable(up == OLDEST ? R.drawable.ic_date : R.drawable.ic_file), false);
        label.setMinHeight(g.dp(48));
        label.setGravity(CENTER_VERTICAL);
        if (active) label.setTextColor(Screen.BLUE);
        g.taps.bind(label, v -> select(!active ? initial : current == up ? down : up));
        g.flex(line, label);
        for (var option : new AlbumOrder[]{up, down}) {
            var arrow = g.button(R.drawable.ic_sort,
                    tr(option.title) + (option.ascending ? tr(R.string.ui_ascending) : tr(R.string.ui_descending)), () -> select(option));
            arrow.setRotation(option.ascending ? 0 : 180);
            arrow.setSelected(current == option);
            g.tint(arrow, current == option ? Screen.BLUE : Screen.MUTED);
            if (current == option) arrow.setBackground(g.shape(Screen.ACTIVE, 16));
            line.addView(arrow, g.dp(48), g.dp(48));
        }
        body.addView(line);
    }

    private void select(AlbumOrder next) {
        dialog.dismiss();
        if (current == next) return;
        next.apply(g, album);
        View icon = g.orderIcon;
        if (icon == null) return;
        icon.setTranslationY(g.dp(8) * (next.ascending ? 1 : -1));
        icon.setAlpha(.35f);
        icon.animate().translationY(0).alpha(1).setDuration(220).start();
    }
}
