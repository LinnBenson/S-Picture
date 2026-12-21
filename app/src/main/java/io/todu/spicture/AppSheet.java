package io.todu.spicture;

import android.view.*;
import android.widget.*;

import androidx.core.widget.NestedScrollView;

import com.google.android.material.bottomsheet.*;

/** 应用内模态面板。背景延伸至窗口底边，安全区只计入一次。 */
final class AppSheet extends BottomSheetDialog {
    private final Screen screen;

    AppSheet(Screen screen) {
        super(screen, com.google.android.material.R.style.Theme_Material3_Light_BottomSheetDialog);
        this.screen = screen;
        setCanceledOnTouchOutside(true);
        getBehavior().setMaxWidth(screen.dp(Screen.PANEL_WIDTH));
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

    void present(LinearLayout body, boolean scrollable) {
        View content = body;
        if (scrollable) {
            var scroll = new NestedScrollView(screen);
            scroll.addView(body);
            content = scroll;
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
        getWindow().setDecorFitsSystemWindows(false);
        // 在 Material 完成窗口挂载后从最外层分发，避免内部重新安装监听器覆盖键盘高度。
        View parent = findViewById(com.google.android.material.R.id.container);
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
