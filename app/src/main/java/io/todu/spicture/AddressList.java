package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import org.json.JSONArray;

/** 首地址沿用表单中的协议和根路径，其余地址只替换主机与端口。 */
final class AddressList {
    private final Network net;
    private final Gallery g;
    private final TextView title;
    private final ArrayList<Endpoint> others = new ArrayList<>();
    private final HashMap<Endpoint, Boolean> results = new HashMap<>();
    boolean updating;

    AddressList(Network net, LinearLayout parent) {
        this.net = net;
        g = net.g;
        title = net.link(parent, tr(R.string.ui_manage_addresses), R.drawable.ic_chevron, this::show);
    }

    static String cachedAddress(Gallery g, String key) {
        // 验证通过后相册仍处于加锁状态，只在受保护的菜单中显示地址。
        if (g.security.locked(key) && !g.security.protectedPrompt) return null;
        try {
            var endpoints = read(new JSONArray(g.prefs.getString(key, "")));
            var current = AddressRoutes.cached(endpoints);
            return current == null ? null : hostPort(current);
        } catch (org.json.JSONException | IllegalArgumentException ignored) {
            return null;
        }
    }

    static List<Endpoint> read(JSONArray config) {
        boolean ssh = config.optBoolean(0);
        Endpoint first = Endpoint.saved(config.optString(1), ssh);
        JSONArray extra = config.optJSONArray(6);
        if (extra == null) return List.of(first);
        var result = new ArrayList<Endpoint>();
        result.add(first);
        for (int i = 0; i < extra.length(); i++) {
            var pair = extra.optJSONArray(i);
            if (pair == null) throw new IllegalArgumentException(tr(R.string.ui_invalid_server_address));
            result.add(first.base() == null ? Endpoint.parse(pair.optString(0), pair.optString(1), ssh)
                    : Endpoint.webHost(first, pair.optString(0), pair.optString(1)));
        }
        return List.copyOf(result);
    }

    // 认证仍绑定完整配置。目录、封面和保险箱只区分地址集合，不区分优先级。
    static String identity(String data) {
        // 只有多地址配置的最后一项是数组，单地址沿用原始字符串。
        if (!data.endsWith("]]")) return data;
        try {
            var config = new JSONArray(data);
            var names = new ArrayList<String>();
            for (var item : read(config)) names.add(item.address(config.getBoolean(0)));
            java.util.Collections.sort(names);
            config.put(1, names.remove(0));
            config.put(6, new JSONArray(names));
            return config.toString();
        } catch (org.json.JSONException | IllegalArgumentException invalid) {
            return data;
        }
    }

    private static Endpoint rebase(Endpoint first, Endpoint item) {
        if (first.base() == null) return item;
        var base = first.base().newBuilder().host(item.host()).port(item.port()).build();
        return new Endpoint(base.host(), base.port(), base);
    }

    void load(List<Endpoint> items) {
        others.clear();
        if (!items.isEmpty()) others.addAll(items.subList(1, items.size()));
        title.setText(others.isEmpty() ? tr(R.string.ui_manage_addresses) : tr(R.string.ui_manage_addresses_count, items.size()));
    }

    JSONArray save(JSONArray config) {
        if (!others.isEmpty()) {
            var extra = new JSONArray();
            for (var item : others) extra.put(new JSONArray().put(item.host()).put(item.port()));
            config.put(extra);
        }
        return config;
    }

    List<Endpoint> all(Endpoint first) {
        var result = new ArrayList<Endpoint>();
        result.add(first);
        for (var item : others) result.add(rebase(first, item));
        return List.copyOf(result);
    }

    private void show() {
        Endpoint first = net.parseEndpoint();
        if (first == null) return;
        var items = new ArrayList<>(all(first));
        results.clear();
        var sheet = g.sheet();
        var body = g.sheetBody(sheet, tr(R.string.ui_address_priority));
        var rows = g.box(true);
        g.pad(rows, 16, 4);
        body.addView(rows, -1, -2);
        render(rows, items);

        var footer = g.box(false);
        g.pad(footer, 16, 8);
        var test = SheetMenu.button(g, tr(R.string.ui_test_all), false, false);
        var add = SheetMenu.button(g, tr(R.string.ui_add_address), true, false);
        footer.addView(test, new LinearLayout.LayoutParams(0, -2, 1));
        var lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.leftMargin = g.dp(12);
        footer.addView(add, lp);
        sheet.footer(footer);
        g.taps.bind(add, v -> edit(rows, items, -1));
        g.taps.bind(test, v -> test(sheet, rows, items, test));
        g.showScrollable(sheet, body);
    }

    private void test(AppSheet sheet, LinearLayout rows, List<Endpoint> items, TextView button) {
        if (!button.isEnabled()) return;
        button.setEnabled(false);
        button.setText(tr(R.string.ui_testing));
        var snapshot = List.copyOf(items);
        results.clear();
        showResults(rows, items);
        var task = g.io.submit(() -> {
            try {
                var available = AddressRoutes.testAll(snapshot);
                g.runOnUiThread(() -> {
                    if (g.isDestroyed() || !sheet.isShowing()) return;
                    // 测试期间允许排序、删除和编辑，结果只跟随原地址。
                    for (int i = 0; i < snapshot.size(); i++)
                        results.put(snapshot.get(i), available[i]);
                    showResults(rows, items);
                    button.setText(tr(R.string.ui_test_again));
                    button.setEnabled(true);
                });
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
        });
        sheet.setOnDismissListener(dialog -> task.cancel(true));
    }

    private void showResults(LinearLayout rows, List<Endpoint> items) {
        for (int i = 0; i < items.size(); i++) {
            TextView status = (TextView) rows.getChildAt(i).getTag();
            showResult(status, items.get(i));
        }
    }

    private void showResult(TextView status, Endpoint item) {
        Boolean ok = results.get(item);
        status.setVisibility(ok == null ? View.GONE : View.VISIBLE);
        if (ok == null) return;
        status.setText(ok ? tr(R.string.ui_reachable) : tr(R.string.ui_unreachable));
        status.setTextColor(ok ? AppTheme.color(0xff176849, 0xff86dabc) : Screen.DANGER);
        status.setBackground(g.shape(ok ? AppTheme.color(0xffdef3e9, 0xff193f35) : AppTheme.color(0xffffe6e7, 0xff48272e), 8));
    }

    private void render(LinearLayout rows, ArrayList<Endpoint> items) {
        rows.removeAllViews();
        for (int i = 0; i < items.size(); i++) {
            int index = i;
            var row = g.box(false);
            row.setMinimumHeight(g.dp(52));
            row.setBaselineAligned(false);
            row.setPaddingRelative(0, 0, items.size() == 1 ? g.dp(16) : 0, 0);
            row.setBackground(g.shape(Screen.BG, 16));
            var icon = new ImageView(g);
            g.icon(icon, R.drawable.ic_cloud);
            g.tint(icon, Screen.MUTED);
            g.pad(icon, 12, 12);
            row.addView(icon, g.dp(48), g.dp(48));
            addAddress(row, items.get(i));
            g.taps.bind(row, v -> edit(rows, items, index));
            if (items.size() > 1) {
                bindDrag(rows, items, row, index);
                var remove = g.button(R.drawable.ic_remove, tr(R.string.ui_remove_address, i + 1), () -> {
                    items.remove(index);
                    apply(rows, items);
                });
                g.tint(remove, Screen.MUTED);
                row.addView(remove, g.dp(48), g.dp(48));
            }
            var lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = g.dp(8);
            rows.addView(row, lp);
        }
    }

    private static String hostPort(Endpoint item) {
        String host = item.host().contains(":") ? "[" + item.host() + "]" : item.host();
        return host + ":" + item.port();
    }

    private void addAddress(LinearLayout row, Endpoint item) {
        var name = g.label(hostPort(item), 16, false);
        name.setSingleLine();
        name.setTextDirection(View.TEXT_DIRECTION_LTR);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));

        // 状态独占一列，与两侧图标共用卡片中线，按当前字号预留三个字的宽度。
        var status = g.label("", 13, true);
        status.setGravity(Gravity.CENTER);
        status.setSingleLine();
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        g.pad(status, 8, 3);
        int width = (int) Math.ceil(status.getPaint().measureText(tr(R.string.ui_unreachable)))
                + status.getPaddingLeft() + status.getPaddingRight();
        var lp = new LinearLayout.LayoutParams(width, -2);
        lp.leftMargin = g.dp(8);
        lp.gravity = Gravity.CENTER_VERTICAL;
        row.addView(status, lp);
        row.setTag(status);
        showResult(status, item);
    }

    private void bindDrag(LinearLayout rows, ArrayList<Endpoint> items, LinearLayout row, int index) {
        var drag = new AddressDrag(rows, row, target -> move(rows, items, index, target));
        row.setOnTouchListener(drag);
        g.taps.longClick(row, drag);
        // 无障碍用户可直接逐项调整，无需打开位置选择菜单。
        for (int target : new int[]{index - 1, index + 1}) {
            if (target < 0 || target >= items.size()) continue;
            String label = tr(R.string.ui_change_priority) + " · " + tr(R.string.ui_position, target + 1);
            ViewCompat.addAccessibilityAction(row, label, (view, args) -> {
                move(rows, items, index, target);
                return true;
            });
        }
    }

    private void move(LinearLayout rows, ArrayList<Endpoint> items, int from, int to) {
        if (from == to || from < 0 || from >= items.size() || to < 0 || to >= items.size()) return;
        items.add(to, items.remove(from));
        apply(rows, items);
    }

    private void edit(LinearLayout rows, ArrayList<Endpoint> items, int index) {
        var box = g.box(true);
        var host = net.field(box, tr(R.string.ui_host));
        host.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        var port = net.field(box, tr(R.string.ui_port_label));
        port.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        var first = items.get(0);
        String fallback = String.valueOf(index < 0 ? first.port() : items.get(index).port());
        port.setHint(fallback);
        if (index >= 0) {
            host.setText(items.get(index).host());
            port.setText(String.valueOf(items.get(index).port()));
        }
        String confirm = net.password.length() > 0 || net.auth.hasIdentity() ? tr(R.string.ui_use_the_same_credentials) : tr(R.string.ui_ok);
        g.prompt(index < 0 ? tr(R.string.ui_add_address) : tr(R.string.ui_edit_address), box, confirm, () -> {
            try {
                host.setError(null);
                port.setError(null);
                String input = net.value(port);
                if (input.isEmpty() && (net.dav || !net.value(host).contains(":"))) input = fallback;
                var next = net.dav ? Endpoint.webHost(first, net.value(host), input)
                        : Endpoint.parse(net.value(host), input, net.ssh);
                if (index >= 0 && next.equals(items.get(index))) return true;
                for (var item : items)
                    if (same(item, next)) throw new IllegalArgumentException(tr(R.string.ui_address_already_exists));
                if (index < 0) items.add(next);
                else items.set(index, next);
                apply(rows, items);
                return true;
            } catch (IllegalArgumentException invalid) {
                var target = invalid instanceof Endpoint.InvalidPort ? port : host;
                target.requestFocus();
                target.setError(invalid.getMessage());
                return false;
            }
        }, null);
    }

    private static boolean same(Endpoint a, Endpoint b) {
        return a.host().equalsIgnoreCase(b.host()) && a.port() == b.port();
    }

    boolean duplicate(Endpoint first) {
        for (var item : others) if (same(first, item)) return true;
        return false;
    }

    private void apply(LinearLayout rows, ArrayList<Endpoint> items) {
        if (net.server != null) net.close();
        updating = true;
        try {
            // 仅调整备用地址时保留用户填写的 SMB 共享路径和端口文本。
            if (!items.get(0).equals(net.parseEndpoint())) net.fillAddress(items.get(0));
            load(items);
        } finally {
            updating = false;
        }
        render(rows, items);
    }
}
