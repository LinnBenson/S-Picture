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

/** 关于页只展示入口，文档和许可在用户点开时加载。 */
final class AboutPage {
    private final Gallery g;
    private static final String SOURCE = "https://github.com/LinnBenson/S-Picture";
    private static final String ISSUES = SOURCE + "/issues";

    AboutPage(Gallery gallery) {
        g = gallery;
    }

    void attach(LinearLayout content) {
        var identity = g.box(true);
        identity.setGravity(CENTER_HORIZONTAL);
        content.addView(identity, -1, -2);
        addIdentity(identity);
        var info = card(content);
        row(info, R.drawable.ic_lock, "隐私政策", "",
                () -> AboutDocument.show(g, "隐私政策", "about/privacy.txt"));
        row(info, R.drawable.ic_edit, "用户协议", "",
                () -> AboutDocument.show(g, "用户协议", "about/terms.txt"));
        row(info, R.drawable.ic_file, "第三方许可", "", this::licenses);
        row(info, R.drawable.ic_backup_inbox, "联系开发者", "GitHub Issues", () -> open(ISSUES));
        var links = card(content);
        row(links, R.drawable.ic_code, "项目源码", "GitHub", () -> open(SOURCE));
        row(links, R.drawable.ic_file, "开源协议", "Apache-2.0",
                () -> AboutDocument.show(g, "Apache-2.0", "licenses/apache-2.0.txt"));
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

    private void row(LinearLayout card, int symbol, String title, String value, Runnable action) {
        if (card.getChildCount() > 0) g.divider(card, 48);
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
        g.taps.bind(row, v -> action.run());
        card.addView(row, -1, -2);
    }

    private void open(String url) {
        try {
            g.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            g.toast("未找到浏览器");
        }
    }

    private void licenses() {
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, "第三方许可");
        var list = card(body);
        license(list, "AndroidX · Media3 · ExifInterface · RecyclerView · HeifWriter", "Apache-2.0", "apache-2.0");
        license(list, "Material Components · Tink · APNG · JXL Coder", "Apache-2.0", "apache-2.0");
        license(list, "OkHttp · Okio · Kotlin", "Apache-2.0", "apache-2.0");
        license(list, "Glide", "BSD · Apache-2.0", "glide");
        license(list, "jcifs-ng", "LGPL-2.1", "jcifs-ng");
        license(list, "JSch · JZlib · jBCrypt", "BSD · ISC", "jsch");
        license(list, "LibVLC 3.7.8", "VideoLAN", "libvlc");
        license(list, "LibVLC 许可", "LGPL-2.1", "libvlc-LGPL-2.1");
        license(list, "JXL Coder", "BSD-3-Clause", "jxl-coder");
        license(list, "libjxl", "BSD-3-Clause", "libjxl");
        license(list, "Brotli", "MIT", "brotli");
        license(list, "libavif", "BSD-2-Clause", "libavif");
        license(list, "LibTIFF", "LibTIFF", "libtiff");
        license(list, "IJG JPEG", "IJG", "ijg");
        g.showScrollable(dialog, body);
    }

    private void license(LinearLayout list, String name, String type, String file) {
        row(list, R.drawable.ic_file, name, type,
                () -> AboutDocument.show(g, name, "licenses/" + file + ".txt"));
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
