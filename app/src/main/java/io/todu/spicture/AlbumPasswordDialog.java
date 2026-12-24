package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;

/** 输入区域随键盘和折叠状态重新居中，窄屏下保留可滚动的操作区。 */
final class AlbumPasswordDialog extends Dialog {
    final EditText first, repeat;
    private final Gallery g;
    private final TextView submit, cancel, error;
    private final ScrollView scroll;

    AlbumPasswordDialog(Gallery gallery, boolean setup, boolean changing) {
        this(gallery, setup, !setup ? tr(R.string.ui_enter_album_password) : changing ? tr(R.string.ui_set_new_password) : tr(R.string.ui_set_album_password),
                setup ? tr(R.string.ui_option_4_20_characters) : tr(R.string.ui_album_password), null);
    }

    AlbumPasswordDialog(Gallery gallery, boolean setup, String title, String hint, String note) {
        super(gallery, AppTheme.dark ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar);
        g = gallery;
        var window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDecorFitsSystemWindows(false);
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(.38f);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        setCanceledOnTouchOutside(false);

        var root = new FrameLayout(g);
        scroll = new ScrollView(g) {
            @Override protected void onMeasure(int width, int height) {
                int size = Math.min(g.dp(400), MeasureSpec.getSize(width));
                super.onMeasure(MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY), height);
            }
        };
        scroll.setBackground(g.shape(Screen.SURFACE, 24));
        scroll.setClipToOutline(true);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        var body = g.box(true);
        g.pad(body, 20, 20);
        scroll.addView(body);
        var heading = g.label(title, 20, true);
        heading.setAccessibilityHeading(true);
        heading.setPadding(0, 0, 0, g.dp(16));
        body.addView(heading, -1, -2);
        if (note != null) {
            var message = g.label(note, 14, false);
            message.setPadding(0, 0, 0, g.dp(12));
            body.addView(message, -1, -2);
        }
        first = field(hint);
        body.addView(first, -1, -2);
        repeat = setup ? field(tr(R.string.ui_confirm_password)) : null;
        if (setup) {
            var params = new LinearLayout.LayoutParams(-1, -2);
            params.topMargin = g.dp(10);
            body.addView(repeat, params);
            first.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            first.setOnEditorActionListener((v, action, event) -> {
                if (action != EditorInfo.IME_ACTION_NEXT) return false;
                repeat.requestFocus();
                return true;
            });
        }
        error = g.label("", 14, false);
        error.setTextColor(Screen.DANGER);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        error.setPadding(0, g.dp(8), 0, 0);
        error.setVisibility(View.GONE);
        body.addView(error, -1, -2);
        var actions = g.box(false);
        actions.setPadding(0, g.dp(18), 0, 0);
        cancel = SheetMenu.button(g, tr(R.string.ui_cancel), false, false);
        submit = SheetMenu.button(g, setup ? tr(R.string.ui_save) : tr(R.string.ui_verify), true, false);
        actions.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        actions.addView(new Space(g), g.dp(12), 1);
        actions.addView(submit, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(actions, -1, -2);
        g.taps.bind(cancel, v -> cancel());
        (setup ? repeat : first).setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            if (submit.isEnabled()) submit.performClick();
            return true;
        });
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime()
                    | WindowInsets.Type.displayCutout());
            int x = g.dp(20), y = g.dp(10);
            v.setPadding(safe.left + x, safe.top + y, safe.right + x, safe.bottom + y);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        window.setLayout(-1, -1);
    }

    private EditText field(String hint) {
        var input = new EditText(g);
        input.setHint(hint);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setTextSize(16);
        input.setTextColor(Screen.INK);
        input.setHintTextColor(Screen.MUTED);
        input.setMinHeight(g.dp(52));
        g.pad(input, 14, 10);
        var background = g.shape(Screen.BG, 14);
        input.setBackground(background);
        input.setOnFocusChangeListener((v, focused) ->
                background.setStroke(g.dp(1), focused ? Screen.BLUE : Screen.FAINT));
        return input;
    }

    void open(Runnable confirm) {
        g.taps.bind(submit, v -> {
            if (submit.isEnabled()) confirm.run();
        });
        show();
        first.requestFocus();
        first.post(() -> {
            if (isShowing()) getWindow().getInsetsController().show(WindowInsets.Type.ime());
        });
    }

    void busy(boolean value) {
        setCancelable(!value);
        submit.setEnabled(!value);
        cancel.setEnabled(!value);
        first.setEnabled(!value);
        if (repeat != null) repeat.setEnabled(!value);
        submit.setAlpha(value ? .5f : 1f);
        error.setVisibility(View.GONE);
    }

    void problem(EditText field, String message) {
        field.requestFocus();
        field.selectAll();
        error.setText(message);
        error.setVisibility(View.VISIBLE);
        scroll.post(() -> field.requestRectangleOnScreen(
                new android.graphics.Rect(0, 0, field.getWidth(), field.getHeight() + error.getHeight())));
    }

    @Override protected void onStop() {
        first.getText().clear();
        if (repeat != null) repeat.getText().clear();
        super.onStop();
    }
}
