package io.todu.spicture;


import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 底部菜单的快捷操作、列表分组和确认按钮共用触控尺寸。 */
final class SheetMenu {

    static LinearLayout group(Screen screen, LinearLayout body) {
        var group = screen.box(true);
        group.setBackground(screen.shape(Screen.BG, Screen.CARD_RADIUS));
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(screen.dp(16), screen.dp(4), screen.dp(16), screen.dp(6));
        body.addView(group, params);
        return group;
    }

    static TextView row(Screen screen, String name, Drawable icon, boolean danger) {
        var item = screen.label(name, Screen.BODY, false);
        if (danger) {
            icon.setTint(Screen.DANGER);
            item.setTextColor(Screen.DANGER);
            item.setBackground(screen.shape(AppTheme.color(0xffffeff0, 0xff48272e), 16));
        }
        screen.menuIcon(item, icon, false);
        screen.styleMenuItem(item);
        return item;
    }

    // 标题保留操作名称，较长的主机名从中间省略，端口仍可见。
    static LinearLayout valueRow(Screen screen, String name, Drawable icon, String value) {
        var row = screen.box(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        screen.styleMenuItem(row);
        var title = screen.label(name, Screen.BODY, false);
        screen.menuIcon(title, icon, false);
        title.setMaxWidth(screen.dp(176));
        row.addView(title, -2, -2);
        var tail = screen.label(value, 14, false);
        tail.setTextColor(Screen.MUTED);
        tail.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        tail.setSingleLine();
        tail.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        var params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMarginStart(screen.dp(10));
        row.addView(tail, params);
        return row;
    }

    static void detail(Screen screen, LinearLayout group, int icon, String text) {
        var line = screen.label(text, 15, false);
        line.setLineSpacing(screen.dp(3), 1);
        line.setTextColor(Screen.INK);
        screen.menuIcon(line, screen.menuDrawable(icon), false);
        screen.pad(line, 0, 7);
        group.addView(line, -1, -2);
    }

    static TextView button(Screen screen, String name, boolean primary, boolean danger) {
        var button = screen.label(name, Screen.BODY, true);
        button.setMinHeight(screen.dp(48));
        button.setGravity(Gravity.CENTER);
        screen.pad(button, 6, 10);
        int accent = danger ? Screen.DANGER : Screen.BLUE;
        button.setTextColor(primary ? Screen.ON_ACCENT : Screen.BLUE);
        button.setBackground(screen.shape(primary ? accent : Screen.ACTIVE, 16));
        screen.feedback(button, 16, primary ? Screen.INK : Screen.BLUE);
        screen.selectable(button);
        return button;
    }

    static void addButton(Screen screen, LinearLayout bar, String name, boolean primary, Runnable action) {
        addButton(screen, bar, name, primary, false, action);
    }

    static void addButton(Screen screen, LinearLayout bar, String name, boolean primary, boolean danger, Runnable action) {
        var button = button(screen, name, primary, danger);
        screen.taps.bind(button, v -> action.run());
        var params = new LinearLayout.LayoutParams(0, -2, 1);
        if (bar.getChildCount() > 0) params.setMarginStart(screen.dp(10));
        bar.addView(button, params);
    }

    // 折叠、分屏或字号变化时根据实际可用宽度重新分行，不依赖设备型号。
    static final class Shortcuts extends ViewGroup {
        private final Screen screen;
        private final int gap;
        private int columns, cellWidth, cellHeight;

        Shortcuts(Screen screen) {
            super(screen);
            this.screen = screen;
            gap = screen.dp(8);
            screen.pad(this, 16, 4);
        }

        void add(String name, Drawable icon, Runnable action) {
            var item = screen.label(name, 14, false);
            int size = screen.dp(24);
            icon.setBounds(0, 0, size, size);
            item.setCompoundDrawables(null, icon, null, null);
            item.setCompoundDrawablePadding(screen.dp(7));
            item.setGravity(Gravity.CENTER);
            item.setMinHeight(screen.dp(76));
            screen.pad(item, 2, 11);
            item.setBackground(screen.shape(AppTheme.color(0xffeaf1fa, 0xff26384d), 16));
            screen.feedback(item);
            screen.selectable(item);
            screen.taps.bind(item, v -> action.run());
            addView(item, -2, -2);
        }

        @Override protected void onMeasure(int width, int height) {
            int available = MeasureSpec.getSize(width) - getPaddingLeft() - getPaddingRight();
            int count = getChildCount();
            int minimum = 0;
            for (int i = 0; i < count; i++) {
                var label = (TextView) getChildAt(i);
                int text = (int) Math.ceil(label.getPaint().measureText(label.getText().toString()));
                minimum = Math.max(minimum, text + screen.dp(10));
            }
            columns = Math.max(1, count);
            while (columns > 1 && (available - gap * (columns - 1)) / columns < minimum)
                columns = columns == 4 ? 2 : 1;
            cellWidth = Math.max(0, (available - gap * (columns - 1)) / columns);
            cellHeight = 0;
            for (int i = 0; i < count; i++) {
                var item = getChildAt(i);
                item.measure(MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                cellHeight = Math.max(cellHeight, item.getMeasuredHeight());
            }
            int rows = (count + columns - 1) / columns;
            setMeasuredDimension(MeasureSpec.getSize(width), rows * (cellHeight + gap));
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            for (int i = 0; i < getChildCount(); i++) {
                int column = i % columns;
                if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) column = columns - 1 - column;
                int x = getPaddingLeft() + column * (cellWidth + gap);
                int y = getPaddingTop() + i / columns * (cellHeight + gap);
                getChildAt(i).layout(x, y, x + cellWidth, y + cellHeight);
            }
        }
    }
}
