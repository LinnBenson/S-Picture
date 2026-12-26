package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static io.todu.spicture.Screen.*;

import android.text.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import androidx.recyclerview.widget.RecyclerView;

/** 搜索输入独立于网格适配器，更新结果时不打断输入法组词。 */
final class SearchField extends LinearLayout {
    private final Gallery g;
    final EditText input;
    private final ImageView clear;

    SearchField(Gallery gallery, String text, boolean fullWidth) {
        super(gallery);
        g = gallery;
        setGravity(Gravity.CENTER_VERTICAL);
        setBaselineAligned(false);
        setBackground(ViewModes.controlBackground(g, fullWidth));
        setPadding(0, 0, 0, fullWidth ? g.dp(ViewModes.ROW_TRIM) : 0);
        setClipToOutline(true);
        var icon = new ImageView(g);
        g.icon(icon, R.drawable.ic_search);
        g.tint(icon, MUTED);
        int iconPadding = fullWidth ? 10 : 12;
        g.pad(icon, 12, iconPadding);
        addView(icon, g.dp(44), g.dp(fullWidth ? 40 : 44));
        input = new EditText(g);
        input.setBackground(null);
        input.setPadding(0, 0, 0, 0);
        input.setSingleLine();
        input.setTextSize(15);
        input.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        input.setTextColor(INK);
        input.setHintTextColor(MUTED);
        input.setHint(tr(g.tab && g.album == null ? R.string.search_albums : R.string.search_filename));
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        input.setText(text);
        input.setSelection(text.length());
        g.flex(this, input);
        clear = g.button(R.drawable.ic_close, tr(R.string.ui_clear), () -> {
            if (input.length() == 0) g.search.close();
            else {
                input.setText("");
                focus();
            }
        });
        g.tint(clear, MUTED);
        addView(clear, g.dp(44), g.dp(fullWidth ? 40 : 44));
        updateClear();
        input.setOnFocusChangeListener((v, focused) -> g.tint(icon, focused ? BLUE : MUTED));
        setOnClickListener(v -> focus());
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            dismiss();
            return true;
        });
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) {
                updateClear();
                g.search.changed(SearchField.this, s.toString());
            }
        });
    }

    private void updateClear() {
        clear.setVisibility(g.search.homeField() && input.length() == 0 ? INVISIBLE : VISIBLE);
        clear.setContentDescription(tr(input.length() == 0 ? R.string.ui_navigate_back : R.string.ui_clear));
    }

    void focus() {
        input.requestFocus();
        input.post(() -> {
            if (input.isAttachedToWindow() && input.hasFocus())
                g.getSystemService(InputMethodManager.class).showSoftInput(input, 0);
        });
    }

    void dismiss() {
        if (input.hasFocus()) {
            g.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(), 0);
            input.clearFocus();
        }
    }

    // 首页首行留白由网格持有。跟随首项移动，避免为每次滚动重新测量标题。
    void follow(RecyclerView grid, FrameLayout parent) {
        var lp = new FrameLayout.LayoutParams(-1, g.dp(ViewModes.ROW_HEIGHT));
        lp.leftMargin = lp.rightMargin = g.dp(GUTTER);
        parent.addView(this, lp);
        grid.setClipToPadding(false);
        if (android.os.Build.VERSION.SDK_INT < 31)
            grid.setPadding(grid.getPaddingLeft(), g.dp(ViewModes.ROW_HEIGHT), grid.getPaddingRight(), grid.getPaddingBottom());
        grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(RecyclerView list, int dx, int dy) {
                align(list);
            }
            @Override public void onScrollStateChanged(RecyclerView list, int state) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) dismiss();
            }
        });
        grid.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> align(grid));
    }

    void align(RecyclerView list) {
        var manager = list.getLayoutManager();
        var first = manager == null ? null : manager.findViewByPosition(0);
        int offset = first != null ? manager.getDecoratedTop(first) - list.getPaddingTop()
                : list.getChildCount() == 0 ? 0 : -g.dp(ViewModes.ROW_HEIGHT);
        setTranslationY(Math.min(0, offset) + list.getTranslationY());
    }
}
