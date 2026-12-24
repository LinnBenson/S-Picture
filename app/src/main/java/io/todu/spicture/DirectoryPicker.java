package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.CENTER;

import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

import java.util.List;
import java.util.function.Consumer;

/** 浏览路径只在确认时写回表单。切换目录时复用弹层，保留上一次成功的列表。 */
final class DirectoryPicker {
    private final Gallery g;
    private final AppSheet sheet;
    private final LinearLayout content;
    private final LinearLayout mask;
    private final TextView status;
    private final Consumer<String> load;
    private final Consumer<String> select;
    private final String root;
    private final boolean ssh;
    private String current;
    private Consumer<String> create;

    void allowCreation(Consumer<String> action) {
        create = action;
    }

    DirectoryPicker(Gallery g, boolean ssh, String root, Consumer<String> load,
            Consumer<String> select, Runnable cancel) {
        this.g = g;
        this.ssh = ssh;
        this.root = root;
        this.load = load;
        this.select = select;
        sheet = g.sheet();
        sheet.setOnCancelListener(d -> cancel.run());
        var body = g.sheetBody(sheet, tr(R.string.ui_choose_folder));
        var frame = new FrameLayout(g);
        content = g.box(true);
        g.pad(content, 16, 0);
        frame.addView(content);
        mask = g.box(true);
        mask.setGravity(CENTER);
        mask.setClickable(true);
        mask.setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(Screen.BG, 0xee));
        mask.addView(new ProgressBar(g), g.dp(32), g.dp(32));
        status = g.label(tr(R.string.ui_connecting_status), 15, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        mask.addView(status, -2, g.dp(48));
        frame.addView(mask);
        // 让列表在横屏和折叠窗口中优先收缩，保留底部确认按钮。
        body.addView(frame, new LinearLayout.LayoutParams(-1, g.dp(440), 1));
        sheet.present(body, false);
    }

    boolean visible() {
        return sheet.isShowing();
    }

    void loading(String message) {
        status.setText(message);
        content.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        mask.setVisibility(View.VISIBLE);
    }

    boolean restore() {
        mask.setVisibility(View.GONE);
        content.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        return current != null;
    }

    void dismiss() {
        sheet.dismiss();
    }

    void show(String path, List<Server.Entry> entries) {
        current = path;
        boolean shares = !ssh && path.equals("/");
        content.removeAllViews();
        var row = g.box(false);
        if (!path.equals(root) && !path.equals("/")) {
            String parent = path.substring(0, path.lastIndexOf('/', path.length() - 2) + 1);
            row.addView(g.button(R.drawable.ic_back, tr(R.string.ui_up_one_level), () -> load.accept(parent)),
                    g.dp(48), g.dp(48));
        }
        var location = g.label(shares ? tr(R.string.ui_shared_folders) : path, 15, true);
        location.setSingleLine();
        location.setEllipsize(TextUtils.TruncateAt.START);
        location.setTextColor(Screen.BLUE);
        g.flex(row, location);
        if (!shares && create != null)
            row.addView(g.button(R.drawable.ic_add, tr(R.string.ui_new_folder), () -> create.accept(path)),
                    g.dp(48), g.dp(48));
        content.addView(row, -1, g.dp(48));
        String[] names = entries.stream().filter(Server.Entry::directory)
                .map(Server.Entry::name)
                .filter(name -> shares || !VaultBackup.FOLDER.equalsIgnoreCase(name))
                .sorted().toArray(String[]::new);
        if (names.length == 0) {
            var empty = g.label(shares ? tr(R.string.ui_no_shares_listed_append_share_to) : tr(R.string.ui_no_subfolders), 15, false);
            empty.setGravity(CENTER);
            empty.setTextColor(Screen.MUTED);
            g.flex(content, empty);
        } else {
            g.flex(content, folders(path, names));
        }
        if (!shares) {
            var confirm = SheetMenu.button(g, tr(R.string.ui_select_this_folder), true, false);
            g.taps.bind(confirm, v -> select.accept(path));
            content.addView(confirm, -1, -2);
        }
        restore();
    }

    private ListView folders(String path, String[] names) {
        var list = new ListView(g);
        list.setDivider(null);
        list.setNestedScrollingEnabled(true);
        list.setSoundEffectsEnabled(false);
        list.setAdapter(new ArrayAdapter<String>(g, android.R.layout.simple_list_item_1, names) {
            @Override
            public View getView(int position, View recycled, ViewGroup parent) {
                var text = (TextView) super.getView(position, recycled, parent);
                if (recycled == null) {
                    text.setTextColor(Screen.INK);
                    text.setTextSize(16);
                    text.setSingleLine();
                    text.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    text.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_folder, 0, 0, 0);
                    if (AppTheme.dark) text.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(Screen.BLUE));
                    text.setCompoundDrawablePadding(g.dp(12));
                    g.pad(text, 8, 0);
                }
                return text;
            }
        });
        list.setOnItemClickListener((a, v, i, id) -> {
            g.taps.tap(v);
            load.accept(path + names[i] + "/");
        });
        return list;
    }
}
