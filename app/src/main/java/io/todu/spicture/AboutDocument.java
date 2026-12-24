package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** 关于页使用随包文档，无需联网，也不在启动时读取许可原文。 */
final class AboutDocument {
    static void show(Gallery g, String title, String asset) {
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, title);
        g.pad(body, 20, 12);
        var loading = g.label(tr(R.string.ui_loading), Screen.BODY, false);
        body.addView(loading);
        g.showScrollable(dialog, body);
        g.io.execute(() -> {
            try (var reader = new BufferedReader(new InputStreamReader(
                    g.getAssets().open(AppLanguage.document(asset)), StandardCharsets.UTF_8))) {
                var text = new StringBuilder();
                for (String line; (line = reader.readLine()) != null;) text.append(line).append('\n');
                boolean policy = asset.startsWith("about/");
                String[] sections = policy ? text.toString().split("\n\n") : new String[]{text.toString()};
                g.runOnUiThread(() -> {
                    if (g.isDestroyed() || !dialog.isShowing()) return;
                    body.removeAllViews();
                    for (String section : sections) {
                        boolean heading = policy && section.startsWith("# ");
                        var label = g.label(heading ? section.substring(2) : section, policy ? 16 : 14, heading);
                        label.setAccessibilityHeading(heading);
                        label.setLineSpacing(g.dp(4), 1);
                        if (policy && AboutPage.EMAIL.equals(section.trim())) {
                            label.setText(AboutPage.EMAIL);
                            label.setTextColor(Screen.BLUE);
                            g.taps.bind(label, v -> AboutPage.contact(g));
                        } else label.setTextIsSelectable(true);
                        label.setPadding(0, heading ? g.dp(12) : 0, 0, g.dp(10));
                        body.addView(label, -1, -2);
                    }
                });
            } catch (IOException failure) {
                g.runOnUiThread(() -> {
                    if (dialog.isShowing()) loading.setText(tr(R.string.ui_could_not_load_document));
                });
            }
        });
    }
}
