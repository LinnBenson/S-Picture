package io.todu.spicture;

import static android.view.Gravity.*;
import static io.todu.spicture.Screen.*;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;

/** 关于页随设置栏切换，展开组件列表时保留当前阅读位置。 */
final class AboutPage {
    private final Gallery g;
    private static final String SOURCE = "https://github.com/LinnBenson/S-Picture";
    private static final String LICENSE = "https://www.apache.org/licenses/LICENSE-2.0";
    boolean expanded;

    AboutPage(Gallery gallery) {
        g = gallery;
    }

    void attach(LinearLayout content) {
        var identity = g.box(true);
        identity.setGravity(CENTER_HORIZONTAL);
        content.addView(identity, -1, -2);
        addIdentity(identity);
        var links = card(content);
        link(links, R.drawable.ic_code, "项目源码", "GitHub", SOURCE);
        g.divider(links, 48);
        link(links, R.drawable.ic_file, "开源协议", "Apache-2.0", LICENSE);
        components(card(content));
        credit(card(content));
    }

    private void addIdentity(LinearLayout group) {
        var logo = new ImageView(g);
        g.icon(logo, R.drawable.logo_ribbon);
        // 前景矢量含自适应图标的安全留白，仅展示中心区域。
        var tile = new android.widget.FrameLayout(g);
        tile.setBackground(g.shape(Color.WHITE, 28));
        tile.setClipToOutline(true);
        tile.addView(logo, new android.widget.FrameLayout.LayoutParams(g.dp(156), g.dp(156), CENTER));
        var params = new LinearLayout.LayoutParams(g.dp(104), g.dp(104));
        params.setMargins(0, g.dp(20), 0, g.dp(16));
        group.addView(tile, params);
        group.addView(g.label("S Picture", 30, true), -2, -2);
        var version = g.label("版本 " + BuildConfig.VERSION_NAME, 13, false);
        version.setTextColor(BLUE);
        version.setBackground(g.shape(ACTIVE, 20));
        g.pad(version, 14, 7);
        var chip = new LinearLayout.LayoutParams(-2, -2);
        chip.topMargin = g.dp(10);
        group.addView(version, chip);
        var intro = g.label("浏览和管理本机与网络相册", 14, false);
        intro.setTextColor(MUTED);
        intro.setGravity(CENTER);
        intro.setPadding(0, g.dp(16), 0, g.dp(32));
        group.addView(intro);
    }

    private LinearLayout card(LinearLayout parent) {
        var card = g.box(true);
        card.setBackground(g.shape(Color.WHITE, CARD_RADIUS));
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = g.dp(16);
        parent.addView(card, params);
        return card;
    }

    private void link(LinearLayout card, int symbol, String title, String value, String url) {
        var row = g.box(false);
        row.setMinimumHeight(g.dp(60));
        g.pad(row, 16, 0);
        var image = new ImageView(g);
        g.icon(image, symbol);
        g.tint(image, BLUE);
        row.addView(image, g.dp(21), g.dp(21));
        var text = g.label(title, BODY, false);
        g.pad(text, 12, 10);
        g.flex(row, text);
        var detail = g.label(value, 14, false);
        detail.setTextColor(MUTED);
        row.addView(detail);
        var arrow = new ImageView(g);
        g.icon(arrow, R.drawable.ic_chevron);
        g.tint(arrow, MUTED);
        arrow.setPadding(g.dp(6), 0, 0, 0);
        row.addView(arrow, g.dp(24), g.dp(18));
        g.feedback(row);
        g.taps.bind(row, v -> {
            try {
                g.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (ActivityNotFoundException e) {
                g.toast("未找到浏览器");
            }
        });
        card.addView(row, -1, -2);
    }

    private void components(LinearLayout card) {
        var heading = g.label("开源组件", CAPTION, true);
        heading.setAccessibilityHeading(true);
        heading.setTextColor(MUTED);
        heading.setPadding(g.dp(18), g.dp(16), 0, g.dp(2));
        card.addView(heading);
        component(card, "AndroidX Media3 · Transformer", "Apache-2.0");
        component(card, "LibVLC 3.7.8", "VideoLAN · LGPL-2.1");
        var more = g.box(true);
        card.addView(more, -1, -2);
        if (expanded) remaining(more);
        var toggle = g.label(expanded ? "收起" : "查看全部组件", 14, true);
        toggle.setTextColor(BLUE);
        toggle.setGravity(CENTER);
        toggle.setMinHeight(g.dp(48));
        g.feedback(toggle);
        g.taps.bind(toggle, v -> {
            expanded = !expanded;
            if (expanded) remaining(more);
            else more.removeAllViews();
            toggle.setText(expanded ? "收起" : "查看全部组件");
        });
        g.divider(card, 18);
        card.addView(toggle, -1, -2);
    }

    private void remaining(LinearLayout more) {
        g.divider(more, 18);
        component(more, "Glide", "BSD-2-Clause · Apache-2.0");
        component(more, "jcifs-ng", "LGPL");
        component(more, "JSch", "BSD-3-Clause · ISC");
        component(more, "JXL Coder", "Apache-2.0 · BSD-3-Clause");
        component(more, "libtiff · IJG JPEG", "libtiff · IJG");
        component(more, "APNG", "Apache-2.0");
        component(more, "libavif", "BSD-2-Clause");
        component(more, "AndroidSVG", "Apache-2.0");
        component(more, "Tink", "Apache-2.0");
        component(more, "Material Components", "Apache-2.0");
        component(more, "AndroidX ExifInterface · RecyclerView", "Apache-2.0");
    }

    private void component(LinearLayout card, String title, String license) {
        if (card.getChildCount() > 1) g.divider(card, 18);
        var row = g.box(true);
        g.pad(row, 18, 12);
        row.addView(g.label(title, 15, true));
        var detail = g.label(license, CAPTION, false);
        detail.setTextColor(MUTED);
        detail.setPadding(0, g.dp(6), 0, 0);
        row.addView(detail);
        card.addView(row, -1, -2);
    }

    private void credit(LinearLayout card) {
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(CENTER);
        card.setMinimumHeight(g.dp(62));
        var brand = new ImageView(g);
        g.icon(brand, R.drawable.todu);
        brand.setContentDescription("Todu.io");
        card.addView(brand, g.dp(76), g.dp(18));
        var line = new View(g);
        line.setBackgroundColor(FAINT);
        var params = new LinearLayout.LayoutParams(g.dp(1), g.dp(16));
        params.setMargins(g.dp(14), 0, g.dp(14), 0);
        card.addView(line, params);
        var text = g.label("开源支持", 14, false);
        text.setTextColor(MUTED);
        card.addView(text);
    }
}
