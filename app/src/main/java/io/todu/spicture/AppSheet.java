package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.view.*;
import android.widget.*;

import androidx.core.widget.NestedScrollView;

import com.google.android.material.bottomsheet.*;

/** 应用内模态面板。背景延伸至窗口底边，安全区只计入一次。 */
final class AppSheet extends BottomSheetDialog {
    private final Screen screen;
    private LinearLayout header;
    private View footer;

    void footer(View buttons) {
        footer = buttons;
    }

    AppSheet(Screen screen) {
        super(screen, AppTheme.dark ? com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog
                : com.google.android.material.R.style.Theme_Material3_Light_BottomSheetDialog);
        this.screen = screen;
        setCanceledOnTouchOutside(true);
        getBehavior().setMaxWidth(screen.dp(Screen.PANEL_WIDTH));
        updateHeight(screen.getWindowManager().getCurrentWindowMetrics().getBounds().height());
        getBehavior().setSkipCollapsed(true);
        getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (screen instanceof Gallery g && (g.security.locked(g.album) || g.security.protectedPrompt
                || g.net != null && g.net.protectedForm)) {
            g.securitySheets.add(this);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    @Override
    protected void onStop() {
        if (screen instanceof Gallery g) g.securitySheets.remove(this);
        super.onStop();
    }

    // 使用当前应用窗口，分屏或折叠时不按整块显示屏计算上限。
    private void updateHeight(int height) {
        if (height <= 0) return;
        int limit = height * 9 / 10;
        if (getBehavior().getMaxHeight() != limit) {
            getBehavior().setMaxHeight(limit);
            if (isShowing()) getWindow().getDecorView().requestLayout();
        }
    }

    LinearLayout body(String title) {
        header = screen.panelHeader(title, tr(R.string.ui_off), this::cancel);
        var body = screen.box(true);
        body.setPadding(0, 0, 0, screen.dp(8));
        return body;
    }

    void present(LinearLayout body, boolean scrollable) {
        View content = body;
        if (scrollable) {
            var scroll = new NestedScrollView(screen);
            scroll.addView(body);
            content = scroll;
        }
        // 标题始终在滚动容器之外。目录选择器使用自己的列表，避免嵌套两层滚动。
        if (header != null) {
            var panelBody = screen.box(true);
            var handle = new View(screen);
            handle.setBackground(screen.shape(AppTheme.color(0xffccd6e2, 0xff58697b), 2));
            var grip = new LinearLayout.LayoutParams(screen.dp(34), screen.dp(4));
            grip.gravity = Gravity.CENTER_HORIZONTAL;
            grip.topMargin = screen.dp(9);
            panelBody.addView(handle, grip);
            panelBody.addView(header, -1, screen.dp(52));
            // 先为操作栏预留空间，长内容在标题和按钮之间滚动。
            panelBody.addView(content, new LinearLayout.LayoutParams(-1, -2, footer == null ? 0 : 1));
            if (footer != null) panelBody.addView(footer, -1, -2);
            content = panelBody;
        }
        setContentView(content);
        FrameLayout panel = findViewById(com.google.android.material.R.id.design_bottom_sheet);
        // Material 在首次布局时安装主题背景，布局结束后再使用统一的顶角和底色。
        panel.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (!(v.getBackground() instanceof android.graphics.drawable.GradientDrawable))
                        v.setBackground(screen.panelBackground());
                });
        panel.setElevation(0);
        panel.setPadding(0, 0, 0, 0);
        show();
        getWindow().setDimAmount(.36f);
        getWindow().setDecorFitsSystemWindows(false);
        // 在 Material 完成窗口挂载后从最外层分发，避免内部重新安装监听器覆盖键盘高度。
        View parent = findViewById(com.google.android.material.R.id.container);
        parent.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot) updateHeight(b - t);
        });
        // 外层处理刘海、侧边导航和键盘，面板自身只为底部导航留出触控间距。
        parent.setOnApplyWindowInsetsListener(
                (v, insets) -> {
                    var bars =
                            insets.getInsets(
                                    WindowInsets.Type.systemBars()
                                            | WindowInsets.Type.displayCutout());
                    int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
                    v.setPadding(bars.left, bars.top, bars.right, 0);
                    panel.setPadding(0, 0, 0, Math.max(ime, bars.bottom));
                    return WindowInsets.CONSUMED;
                });
        parent.requestApplyInsets();
    }
}
