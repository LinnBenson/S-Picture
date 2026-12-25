package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;

/** 输入法挤压可用高度时，优先保留结果提示和清空入口。 */
final class SearchEmpty extends LinearLayout {
    private final Gallery g;
    private final ImageView illustration;
    private final android.widget.TextView title, clear;

    SearchEmpty(Gallery gallery, Runnable reset) {
        super(gallery);
        g = gallery;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setVisibility(GONE);
        illustration = new ImageView(g);
        g.icon(illustration, R.drawable.search_empty);
        g.tint(illustration, Screen.BLUE);
        illustration.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(illustration, g.dp(96), g.dp(80));

        title = g.label("", 17, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        g.pad(title, 16, 8);
        addView(title, -1, -2);

        clear = g.label(tr(R.string.search_reset), 14, true);
        clear.setGravity(Gravity.CENTER);
        clear.setTextColor(Screen.BLUE);
        clear.setBackground(ViewModes.controlBackground(g));
        g.pad(clear, 18, 0);
        g.feedback(clear, 18, Screen.BLUE);
        g.taps.bind(clear, v -> reset.run());
        var params = new LayoutParams(-2, g.dp(ViewModes.CONTROL_HEIGHT));
        params.topMargin = g.dp(8);
        addView(clear, params);
    }

    @Override protected void onMeasure(int width, int height) {
        int available = MeasureSpec.getMode(height) == MeasureSpec.UNSPECIFIED
                ? Integer.MAX_VALUE : MeasureSpec.getSize(height);
        int textHeight = title.getLineHeight() * 2 + g.dp(16);
        boolean inline = available < textHeight + g.dp(56);
        setOrientation(inline ? HORIZONTAL : VERTICAL);
        illustration.setVisibility(available < textHeight + g.dp(136) ? GONE : VISIBLE);
        var label = (LayoutParams) title.getLayoutParams();
        label.width = inline ? 0 : -1;
        label.weight = inline ? 1 : 0;
        var action = (LayoutParams) clear.getLayoutParams();
        action.topMargin = inline ? 0 : g.dp(8);
        action.setMarginEnd(inline ? g.dp(16) : 0);
        super.onMeasure(width, height);
    }

    void reveal() {
        int message = g.tab && g.album == null ? R.string.search_empty_albums
                : g.net.folders.children.isEmpty() ? R.string.search_empty_files : R.string.search_empty;
        if (!tr(message).contentEquals(title.getText())) title.setText(tr(message));
        if (getVisibility() == VISIBLE) return;
        setVisibility(VISIBLE);
        setAlpha(0);
        setTranslationY(g.dp(6));
        animate().alpha(1).translationY(0).setDuration(170).start();
    }
}
