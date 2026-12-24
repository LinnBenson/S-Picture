package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.json.JSONArray;

/** 从现有相册提取连接，凭据仅在选中后按原相册的绑定信息读取。 */
record SavedConnection(String key, String data, boolean ssh, List<Endpoint> endpoints,
        String user, boolean literal) {
    // 连接选择器只保存相册引用，不复制凭据。移除引用不会破坏已有相册。
    static final String PREFIX = "connection:";

    static void clear(Gallery g, Runnable refresh) {
        var entries = list(g, true, false);
        if (entries.isEmpty()) {
            g.toast(tr(R.string.ui_no_saved_connections));
            return;
        }
        String protectedKey = entries.stream().map(SavedConnection::key)
                .filter(g.security::locked).findFirst().orElse(null);
        g.security.access(protectedKey, () -> chooseClear(g, entries, refresh, protectedKey));
    }

    private static void chooseClear(Gallery g, List<SavedConnection> entries, Runnable refresh,
            String protectedKey) {
        var names = new ArrayList<String>();
        names.add(tr(R.string.ui_all_connections));
        for (var item : entries) names.add(item.label(g));
        g.choose(tr(R.string.ui_clear_connection_settings), names.toArray(String[]::new),
                i -> g.menuDrawable(i == 0 ? R.drawable.ic_albums : R.drawable.ic_cloud), index -> {
            var selected = index == 0 ? entries : List.of(entries.get(index - 1));
            var passwords = new android.widget.CheckBox(g);
            passwords.setText(tr(R.string.ui_also_clear_credentials_and_private_keys));
            if (selected.stream().noneMatch(item -> g.prefs.getBoolean(PREFIX + item.key, true))) {
                passwords.setChecked(true);
                passwords.setEnabled(false);
                passwords.setText(tr(R.string.ui_clear_credentials_and_private_keys));
            }
            var details = g.box(true);
            details.addView(g.label(tr(R.string.ui_network_albums_will_be_kept), 15, false));
            passwords.setTextColor(Screen.INK);
            passwords.setMinHeight(g.dp(48));
            details.addView(passwords);
            String title = index == 0 ? tr(R.string.ui_clear_all_connection_settings) : tr(R.string.ui_clear_connections_question);
            g.security.prompt(protectedKey, () -> g.dangerPrompt(title, details,
                    tr(R.string.ui_clear), () -> {
                        var edit = g.prefs.edit();
                        for (var entry : selected) {
                            edit.putBoolean(PREFIX + entry.key, false);
                            if (passwords.isChecked()) {
                                g.generating.stop(entry.key);
                                edit.remove(AlbumPasswords.slot(entry.key));
                            }
                        }
                        edit.apply();
                        refresh.run();
                        g.toast(tr(R.string.ui_clear_complete));
                        return true;
                    }, null));
        });
    }

    static List<SavedConnection> list(Gallery g) {
        return list(g, false, false);
    }

    // 清除快捷连接不会移除相册，传输仍可通过相册配置重新登录。
    static List<SavedConnection> destinations(Gallery g) {
        return list(g, false, true);
    }

    private static List<SavedConnection> list(Gallery g, boolean includePasswords, boolean allAlbums) {
        var result = new ArrayList<SavedConnection>();
        for (var entry : g.prefs.getAll().entrySet()) {
            if (!entry.getKey().startsWith("net:") || !(entry.getValue() instanceof String data))
                continue;
            if (!allAlbums && !g.prefs.getBoolean(PREFIX + entry.getKey(), true)
                    && (!includePasswords || !g.prefs.contains(AlbumPasswords.slot(entry.getKey()))))
                continue;
            try {
                var config = new JSONArray(data);
                boolean ssh = config.getBoolean(0);
                var endpoints = AddressList.read(config);
                result.add(new SavedConnection(entry.getKey(), data, ssh, endpoints,
                        config.getString(2), config.optBoolean(5, false)));
            } catch (org.json.JSONException | IllegalArgumentException ignored) {
                // 单个相册配置损坏时，其他连接仍可选择。
            }
        }
        result.sort(Comparator.comparing(SavedConnection::protocol)
                .thenComparing(SavedConnection::key, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(SavedConnection::key));
        return result;
    }

    Endpoint endpoint() { return endpoints.get(0); }

    private String protocol() {
        return endpoint().base() != null ? "WebDAV" : ssh ? "SFTP" : "SMB";
    }

    String label(Gallery g) {
        return protocol() + ": " + g.title(key);
    }

    NetworkLogin login(Gallery g) {
        return NetworkLogin.read(g, key, data);
    }
}
