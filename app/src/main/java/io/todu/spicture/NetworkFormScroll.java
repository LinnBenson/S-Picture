package io.todu.spicture;

import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/** 表单保持单列，只在可用宽度足够时合并相关字段。 */
final class NetworkFormScroll extends ScrollView {
    private static final int MAX_WIDTH = 640;
    final LinearLayout body;
    final Fields credentials, directory, appearance;
    final LinearLayout action;
    private final Gallery g;
    private int lastWidth, lastHeight;

    NetworkFormScroll(Gallery g) {
        super(g);
        this.g = g;
        body = g.box(true);
        int padding = g.dp(Screen.GUTTER);
        body.setPadding(padding, g.dp(8), padding, padding);
        credentials = new Fields(g, true);
        directory = new Fields(g, false);
        appearance = new Fields(g, false);
        setVerticalScrollBarEnabled(false);
        action = g.box(true);
        addView(body, -1, -2);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        // 仅限制输入区宽度，标题栏与相册详情页一样铺满窗口。
        int width = Math.min(MeasureSpec.getSize(widthSpec), g.dp(MAX_WIDTH));
        widthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY);
        boolean wide = width >= g.dp(600);
        // 大字体继续使用纵排，避免扫描范围、文件夹和密钥名称互相挤压。
        credentials.wide = directory.wide = appearance.wide = wide
                && getResources().getConfiguration().fontScale <= 1.3f;
        super.onMeasure(widthSpec, heightSpec);
    }

    // 保留原控件及焦点。窄屏按原顺序纵排，宽屏把认证选项放在输入框上方，
    // SMB 域名选项则放在用户名下方。无需私钥口令时用户名独占整行。
    static final class Fields extends ViewGroup {
        final LinearLayout first, second, options;
        private final Gallery g;
        private boolean wide;

        Fields(Gallery g, boolean login) {
            super(g);
            this.g = g;
            first = g.box(true);
            second = g.box(true);
            options = login ? g.box(true) : null;
            addView(first);
            if (options != null) addView(options);
            addView(second);
        }

        private int measureField(View field, int width) {
            if (field == null || field.getVisibility() == GONE) return 0;
            field.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            return field.getMeasuredHeight();
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec);
            int half = Math.max(0, (width - g.dp(16)) / 2);
            int extra = measureField(options, width);
            int right = measureField(second, wide ? half : width);
            int left = measureField(first, wide && right > 0 ? half : width);
            setMeasuredDimension(width, extra + (wide ? Math.max(left, right) : left + right));
        }

        private void place(View field, int start, int top) {
            if (field == null || field.getVisibility() == GONE) return;
            int width = field.getMeasuredWidth();
            int left = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? getWidth() - start - width : start;
            field.layout(left, top, left + width, top + field.getMeasuredHeight());
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int extra = options == null ? 0 : options.getMeasuredHeight();
            int firstHeight = first.getMeasuredHeight();
            if (!wide) {
                place(first, 0, 0);
                place(options, 0, firstHeight);
                place(second, 0, firstHeight + extra);
                return;
            }
            int height = getHeight() - extra;
            int top = options != null && g.net.ssh ? extra : 0;
            place(options, 0, top == 0 ? height : 0);
            place(first, 0, top + (height - firstHeight) / 2);
            int gap = height - second.getMeasuredHeight();
            place(second, getWidth() - second.getMeasuredWidth(), top + (options == null ? gap : gap / 2));
        }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        int width = r - l, height = b - t;
        // 字段换行时，相册名称的位置也会改变，即使键盘高度没变。
        if ((width != lastWidth || height != lastHeight) && findFocus() instanceof EditText input) {
            Rect rect = new Rect();
            input.getDrawingRect(rect);
            offsetDescendantRectToMyCoords(input, rect);
            int bottom = rect.bottom + g.dp(8);
            if (bottom > getScrollY() + height) scrollTo(0, bottom - height);
            else if (rect.top < getScrollY()) scrollTo(0, rect.top);
        }
        lastWidth = width;
        lastHeight = height;
    }
}
