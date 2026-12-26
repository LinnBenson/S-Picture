package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;

import android.app.*;
import android.content.res.ColorStateList;
import androidx.appcompat.widget.SwitchCompat;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

abstract class Screen extends Activity {
    static final int PANEL_WIDTH = 560,
            GUTTER = 16,
            PAGE_HEADER = 56,
            CARD_RADIUS = 18,
            CAPTION = 13,
            BODY = 16,
            SECTION = 18;
    static int BG, SURFACE, INK, MUTED, FAINT, ACTIVE, BLUE, DANGER, ON_ACCENT;

    // 强调色在深色下更亮，实心按钮上的文字相应改用深色。
    static void applyColors() {
        BG = AppTheme.color(0xfff6f8fb, 0xff10151c);
        SURFACE = AppTheme.color(Color.WHITE, 0xff1c2530);
        INK = AppTheme.color(0xff152436, 0xffe7eef7);
        MUTED = AppTheme.color(0xff4c6075, 0xffafc0d3);
        FAINT = AppTheme.color(0xffe7edf4, 0xff334252);
        ACTIVE = AppTheme.color(0xffdce9f7, 0xff263f59);
        BLUE = AppTheme.color(0xff214f7b, 0xff9dcdff);
        DANGER = AppTheme.color(0xffb3313c, 0xffffa5ac);
        ON_ACCENT = AppTheme.color(Color.WHITE, 0xff102031);
    }

    final ExecutorService io = Executors.newFixedThreadPool(3);
    FrameLayout root;
    private final Paint edgePaint = new Paint();
    private int bottomSurface;
    FrostedShell exitingTab;

    // 只延伸背景，不让可点击内容进入手势区或刘海区。
    void surfaces(int bottom) {
        bottomSurface = bottom;
        root.invalidate();
    }

    SharedPreferences prefs;
    TapFeedback taps;
    private boolean barsHidden;
    private boolean defaultNavContrast;

    @Override
    protected void onCreate(Bundle state) {
        prefs = getSharedPreferences("gallery", MODE_PRIVATE);
        AppTheme.apply(prefs, getResources().getConfiguration());
        if (AppTheme.dark) setTheme(this instanceof ShareReceiver ? R.style.ShareDark : R.style.GalleryDark);
        super.onCreate(state);
        taps = new TapFeedback(this);
        root = contentFrame();
        root.setWillNotDraw(false);
        getWindow().setDecorFitsSystemWindows(false);
        defaultNavContrast = getWindow().isNavigationBarContrastEnforced();
        var attributes = getWindow().getAttributes();
        attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(attributes);
        root.setOnApplyWindowInsetsListener(
                (v, insets) -> {
                    // 相册始终保持相同的安全区，下滑退出时不重新测量底下的网格。
                    var safe = safeArea(insets);
                    // 宽屏手势导航由应用铺底，切回按键导航或外屏时恢复系统对比度策略。
                    boolean gestures = wideGestures(insets);
                    boolean contrast = defaultNavContrast && !gestures;
                    if (getWindow().isNavigationBarContrastEnforced() != contrast)
                        getWindow().setNavigationBarContrastEnforced(contrast);
                    var edges = android.graphics.Insets.max(safe, insets.getInsets(WindowInsets.Type.ime()));
                    keyboardChanged(edges.bottom > safe.bottom);
                    boolean bottomChanged = edges.bottom != v.getPaddingBottom();
                    v.setPadding(edges.left, edges.top, edges.right, edges.bottom);
                    if (bottomChanged) v.invalidate();
                    return insets;
                });
        setContentView(root);
    }

    abstract void keyboardChanged(boolean visible);

    private boolean wideGestures(WindowInsets insets) {
        return wide() && insets.getInsets(WindowInsets.Type.tappableElement()).bottom == 0;
    }

    // 内屏的手势热区和收起前的任务栏都可能高于实际导航栏，不用它们撑开列表。
    Insets safeArea(WindowInsets insets) {
        int bars = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
        var safe = insets.getInsetsIgnoringVisibility(bars);
        if (!wideGestures(insets)) return safe;
        int nav = WindowInsets.Type.navigationBars();
        int height = insets.isVisible(nav) ? insets.getInsets(nav).bottom
                : insets.getInsetsIgnoringVisibility(nav).bottom;
        // 只限制没有可点击按钮的手势条，保留屏幕缺口及其他系统控件的安全区。
        int bottom = Math.max(insets.getInsetsIgnoringVisibility(bars & ~nav).bottom,
                Math.min(height, dp(24)));
        return Insets.of(safe.left, safe.top, safe.right, bottom);
    }

    void immersiveMedia(boolean enabled) {
        if (barsHidden == enabled) return;
        barsHidden = enabled;
        var bars = getWindow().getInsetsController();
        bars.setSystemBarsBehavior(enabled
                ? WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                : WindowInsetsController.BEHAVIOR_DEFAULT);
        if (enabled) bars.hide(WindowInsets.Type.systemBars());
        else bars.show(WindowInsets.Type.systemBars());
    }

    FrameLayout contentFrame() {
        return new FrameLayout(this) {
            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                if (bottomSurface != 0 && getPaddingBottom() > 0) {
                    edgePaint.setColor(bottomSurface);
                    canvas.drawRect(0, getHeight() - getPaddingBottom(), getWidth(), getHeight(), edgePaint);
                }
                if (getChildAt(0) instanceof FrostedShell shell) shell.drawGlass(canvas);
                // 退出页由 startViewTransition 保留，绘制次序与正文一致。
                if (exitingTab != null) exitingTab.drawGestureArea(canvas, true);
            }
        };
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    void background(int color) {
        root.setBackgroundColor(color);
        int flags =
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        getWindow()
                .getInsetsController()
                .setSystemBarsAppearance(
                        AppTheme.dark || color == Color.BLACK ? 0 : flags, flags);
    }

    int dp(float n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    int width() {
        return getResources().getConfiguration().screenWidthDp;
    }

    boolean wide() {
        return width() >= 600;
    }

    void pad(View v, int x, int y) {
        v.setPadding(dp(x), dp(y), dp(x), dp(y));
    }

    void divider(LinearLayout parent, int inset) {
        View line = new View(this);
        line.setBackgroundColor(FAINT);
        var lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(.7f)));
        lp.setMargins(dp(inset), 0, dp(12), 0);
        parent.addView(line, lp);
    }

    void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    LinearLayout box(boolean vertical) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        l.setGravity(CENTER_VERTICAL);
        return l;
    }

    void flex(LinearLayout parent, View child) {
        boolean vertical = parent.getOrientation() == LinearLayout.VERTICAL;
        parent.addView(
                child, new LinearLayout.LayoutParams(vertical ? -1 : 0, vertical ? 0 : -1, 1));
    }

    TextView label(String text, int size, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setIncludeFontPadding(false);
        t.setTextColor(INK);
        t.setTextSize(size);
        t.setGravity(CENTER_VERTICAL);
        if (bold) t.setTypeface(Typeface.create(Typeface.DEFAULT, size >= 24 ? 700 : 600, false));
        return t;
    }

    void icon(ImageView view, int id) {
        view.setImageResource(id);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
    }

    void tint(ImageView view, int color) {
        view.setImageTintList(android.content.res.ColorStateList.valueOf(color));
    }

    // 轮廓只标识键盘和方向键焦点，触摸按压不改变控件外观。
    void feedback(View view) {
        feedback(view, 14, BLUE);
    }

    void feedback(View view, int radius, int accent) {
        var states = new StateListDrawable();
        var focus = shape(Color.TRANSPARENT, radius);
        focus.setStroke(dp(2), accent);
        states.addState(new int[] {android.R.attr.state_focused}, focus);
        states.addState(new int[] {}, new ColorDrawable(Color.TRANSPARENT));
        view.setForeground(states);
    }

    void selectable(View view) {
        view.setFocusable(true);
        view.setAccessibilityDelegate(
                new View.AccessibilityDelegate() {
                    @Override
                    public void onInitializeAccessibilityNodeInfo(
                            View host, android.view.accessibility.AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        info.setClassName(Button.class.getName());
                        info.setSelected(host.isSelected());
                        info.setClickable(true);
                    }
                });
    }

    ImageView button(int id, String desc, Runnable action) {
        ImageView v = new ImageView(this);
        icon(v, id);
        if (AppTheme.dark) tint(v, INK);
        v.setContentDescription(desc);
        pad(v, 12, 12);
        feedback(v);
        taps.bind(v, b -> action.run());
        return v;
    }

    static final int ACTION_ICON_SIZE = 22;

    // 首页与相册内的操作栏高度不同，按实际高度居中，保留完整的触摸区域。
    void sizeActionIcon(View item, int height) {
        int space = Math.max(0, height - dp(ACTION_ICON_SIZE));
        item.setPadding(dp(10), space / 2, dp(10), space - space / 2);
    }

    // 大图和多选共用底部操作区，触控范围覆盖整个分区。
    ImageView iconAction(LinearLayout bar, int icon, String name, Runnable action) {
        var item = button(icon, name, action);
        selectable(item);
        tint(item, INK);
        sizeActionIcon(item, dp(60));
        flex(bar, item);
        return item;
    }

    void bindFavorite(ImageView button, boolean marked) {
        button.setSelected(marked);
        button.setContentDescription(marked ? tr(R.string.ui_remove_from_favorites) : tr(R.string.ui_favorite));
        icon(button, marked ? R.drawable.ic_favorite : R.drawable.ic_heart);
        tint(button, marked ? AppTheme.color(0xffbf3654, 0xffff8ba3) : INK);
    }

    LinearLayout bar(String name, Runnable back) {
        LinearLayout row = box(false);
        pad(row, back == null ? GUTTER : 6, 0);
        if (back != null) row.addView(button(R.drawable.ic_back, tr(R.string.ui_navigate_back), back), dp(48), dp(48));
        TextView title = label(name, back == null ? 29 : 20, true);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        flex(row, title);
        return row;
    }

    AppSheet sheet() {
        return new AppSheet(this);
    }

    GradientDrawable panelBackground() {
        var surface = shape(SURFACE, 0);
        float r = dp(26);
        surface.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        return surface;
    }

    LinearLayout panelHeader(String title, String closeLabel, Runnable close) {
        var header = box(false);
        header.setPadding(dp(20), 0, dp(8), 0);
        var heading = label(title, SECTION, true);
        heading.setAccessibilityHeading(true);
        heading.setMaxLines(1);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        flex(header, heading);
        var dismiss = button(R.drawable.ic_down, closeLabel, close);
        pad(dismiss, 14, 14);
        tint(dismiss, MUTED);
        header.addView(dismiss, dp(48), dp(48));
        return header;
    }

    LinearLayout sheetBody(AppSheet dialog, String title) {
        return dialog.body(title);
    }

    void showScrollable(AppSheet dialog, LinearLayout body) {
        dialog.present(body, true);
    }

    // 表单、指纹确认和诊断共用相同退出语义。校验不通过时保留输入。
    AppSheet prompt(
            String title,
            View content,
            String positive,
            java.util.function.BooleanSupplier confirm,
            Runnable cancel) {
        return prompt(title, content, positive, confirm, cancel, null, null);
    }

    AppSheet prompt(String title, View content, String positive,
            java.util.function.BooleanSupplier confirm, Runnable cancel,
            String extra, java.util.function.BooleanSupplier extraAction) {
        return prompt(title, content, positive, confirm, cancel, extra, extraAction, false);
    }

    AppSheet dangerPrompt(String title, View content, String positive,
            java.util.function.BooleanSupplier confirm, Runnable cancel) {
        return prompt(title, content, positive, confirm, cancel, null, null, true);
    }

    AppSheet prompt(String title, View content, String positive,
            java.util.function.BooleanSupplier confirm, Runnable cancel,
            String extra, java.util.function.BooleanSupplier extraAction, boolean danger) {
        var dialog = sheet();
        var body = sheetBody(dialog, title);
        var lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(16), dp(4), dp(16), dp(8));
        if (content instanceof TextView text && !(text instanceof EditText)
                && !(text instanceof CompoundButton)) {
            text.setTextColor(MUTED);
            text.setTextSize(BODY);
            text.setLineSpacing(dp(4), 1);
            pad(text, 4, 4);
        } else {
            pad(content, 14, 10);
            content.setBackground(shape(BG, 14));
            content.setMinimumHeight(dp(52));
        }
        body.addView(content, lp);
        var buttons = box(false);
        buttons.setPadding(dp(16), dp(4), dp(16), dp(12));
        SheetMenu.addButton(this, buttons, tr(R.string.ui_cancel), false, dialog::cancel);
        if (extra != null) SheetMenu.addButton(this, buttons, extra, false, () -> {
            if (extraAction.getAsBoolean()) dialog.dismiss();
        });
        SheetMenu.addButton(this, buttons, positive, true, danger, () -> {
            if (confirm.getAsBoolean()) dialog.dismiss();
        });
        dialog.footer(buttons);
        if (cancel != null) dialog.setOnCancelListener(d -> cancel.run());
        showScrollable(dialog, body);
        return dialog;
    }

    void sortSheet(
            String title, String[] names, IntUnaryOperator icons, int selected,
            java.util.function.IntConsumer choose) {
        sortSheet(title, names, icons, selected, choose, false);
    }

    void sortSheet(
            String title,
            String[] names,
            IntUnaryOperator icons,
            int selected,
            java.util.function.IntConsumer choose,
            boolean editLast) {
        var dialog = sheet();
        var body = sheetBody(dialog, title);
        var card = SheetMenu.group(this, body);
        for (int i = 0; i < names.length; i++) {
            int index = i;
            boolean checked = i == selected;
            var option = label(names[i], BODY, checked);
            option.setSelected(checked);
            styleMenuItem(option);
            if (checked) {
                option.setTextColor(BLUE);
                option.setBackground(shape(ACTIVE, 14));
            }
            menuIcon(option, menuDrawable(icons.applyAsInt(i)), checked);
            taps.bind(
                    option,
                    v -> {
                        dialog.dismiss();
                        if (!checked || (editLast && index == names.length - 1))
                            choose.accept(index);
                    });
            card.addView(option, -1, -2);
        }
        showScrollable(dialog, body);
    }

    SwitchCompat toggleControl(String title) {
        SwitchCompat control = new SwitchCompat(new ContextThemeWrapper(
                this, AppTheme.dark ? androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
                        : androidx.appcompat.R.style.Theme_AppCompat_Light_NoActionBar));
        control.setBackground(null);
        control.setText(title);
        control.setTextColor(Screen.INK);
        control.setTextSize(Screen.BODY);
        control.setGravity(CENTER_VERTICAL);
        control.setMinHeight(dp(52));
        control.setPadding(dp(14), dp(6), dp(14), dp(6));
        control.setSwitchPadding(dp(10));
        control.setShowText(false);
        control.setSwitchMinWidth(dp(52));
        control.setSplitTrack(false);
        // 轨道负责水平内边距，滑块只做垂直内缩，避免两端溢到白卡上。
        int inset = dp(4);
        var thumb = shape(Color.WHITE, 11);
        thumb.setSize(dp(22), dp(22));
        var knob = new LayerDrawable(new Drawable[] {thumb});
        knob.setLayerInset(0, 0, inset, 0, inset);
        control.setThumbDrawable(knob);
        control.setThumbTintList(new ColorStateList(
                new int[][] {{android.R.attr.state_checked}, {}}, new int[] {ON_ACCENT, Color.WHITE}));
        var track = shape(Screen.BLUE, 16);
        track.setSize(dp(52), dp(30));
        track.setPadding(inset, 0, inset, 0);
        control.setTrackDrawable(track);
        control.setTrackTintList(
                new ColorStateList(
                        new int[][] {{android.R.attr.state_checked}, {}},
                        new int[] {Screen.BLUE, 0xff697789}));
        return control;
    }

    // 图标随文字一起布局，整行共用点击区域和无障碍标签。
    Drawable menuDrawable(int resource) {
        Drawable icon = getDrawable(resource).mutate();
        icon.setTint(BLUE);
        return icon;
    }

    void menuIcon(TextView label, Drawable icon, boolean checked) {
        int size = dp(22);
        icon.setBounds(0, 0, size, size);
        Drawable check = checked ? menuDrawable(R.drawable.ic_check) : null;
        if (check != null) check.setBounds(0, 0, size, size);
        label.setCompoundDrawablesRelative(icon, null, check, null);
        label.setCompoundDrawablePadding(dp(14));
    }

    IntFunction<Drawable> menuIcons(int... resources) {
        return index -> menuDrawable(resources[index]);
    }

    void choose(String title, String[] options, IntFunction<Drawable> icons,
            java.util.function.IntConsumer action) {
        choose(title, options, icons, null, action);
    }

    // 带当前值的操作行与普通菜单项共用文字边距和最小触控高度。
    void styleMenuItem(View item) {
        pad(item, 16, 11);
        item.setMinimumHeight(dp(52));
        feedback(item);
    }

    void choose(String title, String[] options, IntFunction<Drawable> icons, View extra,
            java.util.function.IntConsumer action) {

        choose(title, options, icons, extra, 0, -1, action);
    }

    // 自定义行只占显示位置，不改变菜单操作的索引。
    void choose(String title, String[] options, IntFunction<Drawable> icons, View extra,
            int extraIndex, int dangerIndex, java.util.function.IntConsumer action) {
        choose(title, options, icons, extra, extraIndex, dangerIndex, null, action);
    }

    void choose(String title, String[] options, IntFunction<Drawable> icons, View extra,
            int extraIndex, int dangerIndex, IntFunction<String> values, java.util.function.IntConsumer action) {
        var dialog = sheet();
        LinearLayout body = sheetBody(dialog, title);
        var group = SheetMenu.group(this, body);
        for (int i = 0; i < options.length; i++) {
            int index = i;
            String value = values == null ? null : values.apply(i);
            View item = value == null ? SheetMenu.row(this, options[i], icons.apply(i), i == dangerIndex)
                    : SheetMenu.valueRow(this, options[i], icons.apply(i), value);
            taps.bind(
                    item,
                    v -> {
                        dialog.dismiss();
                        action.accept(index);
                    });
            var section = i == dangerIndex && options.length > 1 ? SheetMenu.group(this, body) : group;
            section.addView(item, -1, -2);
        }
        if (extra != null && extra.isClickable()) {
            styleMenuItem(extra);
            group.addView(extra, extraIndex, new LinearLayout.LayoutParams(-1, -2));
        } else if (extra != null) {
            var params = new LinearLayout.LayoutParams(-1, -2);
            params.setMargins(dp(20), dp(4), dp(20), dp(10));
            if (extra instanceof TextView hint) {
                hint.setTextColor(MUTED);
                hint.setLineSpacing(dp(3), 1);
            }
            body.addView(extra, extraIndex, params);
        }
        showScrollable(dialog, body);
    }

    void task(Runnable work, Runnable done) {
        io.execute(
                () -> {
                    try {
                        work.run();
                        runOnUiThread(
                                () -> {
                                    if (!isDestroyed()) done.run();
                                });
                    } catch (Exception e) {
                        runOnUiThread(() -> toast(tr(R.string.ui_operation_failed_try_again)));
                    }
                });
    }
}
