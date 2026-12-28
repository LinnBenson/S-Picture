package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;

import java.io.*;
import java.util.*;

final class Network {
    final Gallery g;
    private AddressList addresses;
    private LinearLayout connectionCard;
    Server server;
    volatile Server uploadServer;
    final PreviewQueue previews;
    boolean active, ssh, dav;
    private DirectoryPicker picker;
    private Server.Entry coverEntry;
    private long latestEntry;
    EditText host, port, user, password, name;
    TextView folder, coverButton;
    String path = "/", coverUri = "";
    LinearLayout form;
    volatile int generation;
    private RemoteDownloads downloads;
    private CheckBox domainLogin;
    private TextView smbTab, sftpTab, davTab, httpWarning;
    private boolean reusedPassword;
    private boolean hadPassword;
    boolean protectedForm;
    private String protectedKey;
    final SftpPicker keys;
    SftpForm auth;
    private String browseRoot = "/";
    private AppSheet progress;
    private TextView status;

    private RemoteDownloads transfers() {
        if (downloads == null) downloads = new RemoteDownloads(g);
        return downloads;
    }

    Network(Gallery g) {
        this.g = g;
        keys = new SftpPicker(g);
        display = new ScanDisplay(g);
        previews = new PreviewQueue(g);
    }

    EditText field(LinearLayout box, String title) {
        return field(box, g.label(title, 14, true));
    }

    EditText field(LinearLayout box, TextView label) {
        label.setTextColor(Screen.MUTED);
        label.setTextSize(14);
        box.addView(label, -1, g.dp(34));
        EditText input = new EditText(g);
        input.setId(View.generateViewId());
        label.setLabelFor(input.getId());
        input.setSingleLine();
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
        input.setTextSize(16);
        input.setTextColor(Screen.INK);
        input.setHintTextColor(Screen.MUTED);
        var focus = g.shape(Screen.BG, 14);
        focus.setStroke(Math.max(1, g.dp(1)), Screen.BLUE);
        var states = new android.graphics.drawable.StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focus);
        states.addState(new int[0], g.shape(Screen.BG, 14));
        input.setBackground(states);
        g.pad(input, 14, 0);
        box.addView(input, -1, g.dp(48));
        return input;
    }

    TextView link(LinearLayout box, String label, int icon, Runnable action) {
        LinearLayout row = g.box(false);
        var t = g.label(label, 16, false);
        t.setSingleLine();
        t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        int leading = icon == R.drawable.ic_chevron
                ? box == connectionCard ? R.drawable.ic_cloud : R.drawable.ic_lock : icon;
        g.menuIcon(t, g.menuDrawable(leading), false);
        var arrow = g.menuDrawable(R.drawable.ic_chevron);
        arrow.setTint(Screen.MUTED);
        arrow.setBounds(0, 0, g.dp(18), g.dp(18));
        t.setCompoundDrawablesRelative(t.getCompoundDrawablesRelative()[0], null, arrow, null);
        g.flex(row, t);
        g.feedback(row);
        g.taps.bind(row, v -> action.run());
        box.addView(row, -1, g.dp(48));
        return t;
    }

    void submit(LinearLayout box, String label, Runnable click) {
        var button = g.label(label, 16, true);
        button.setGravity(CENTER);
        button.setTextColor(Screen.ON_ACCENT);
        button.setBackground(g.shape(Screen.BLUE, 16));
        g.taps.bind(button, v -> click.run());
        box.addView(button, -1, g.dp(52));
    }

    void display(View page) {
        g.background(Screen.BG);
        g.surfaces(0);
        g.root.removeAllViews();
        if (page.getParent() instanceof ViewGroup old) old.removeView(page);
        if (page == form) {
            g.root.addView(page, -1, -1);
            PageMotion.page(g, page, false);
            return;
        }
        var frame =
                new FrameLayout(g) {
                    @Override
                    protected void onMeasure(int w, int h) {
                        int limit = Math.min(MeasureSpec.getSize(w), g.dp(600));
                        super.onMeasure(MeasureSpec.makeMeasureSpec(limit, MeasureSpec.EXACTLY), h);
                    }
                };
        frame.addView(page);
        g.root.addView(frame, new FrameLayout.LayoutParams(-1, -1, CENTER));
        PageMotion.page(g, frame, false);
    }

    private LinearLayout card(LinearLayout parent) {
        var card = g.box(true);
        card.setBackground(g.shape(Screen.SURFACE, 22));
        card.setPadding(g.dp(16), g.dp(10), g.dp(16), g.dp(16));
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = g.dp(12);
        parent.addView(card, params);
        return card;
    }

    private void protocolSwitch(LinearLayout parent) {
        var row = new SlidingRail(g, Screen.SURFACE, 24, false);
        row.setBackground(g.shape(Screen.FAINT, 28));
        g.pad(row, 4, 4);
        var params = new LinearLayout.LayoutParams(-1, g.dp(56));
        params.setMargins(0, g.dp(4), 0, g.dp(6));
        parent.addView(row, params);
        smbTab = g.label("SMB", 16, true);
        sftpTab = g.label("SFTP", 16, true);
        davTab = g.label("WebDAV", 16, true);
        for (var tab : new TextView[] {smbTab, sftpTab, davTab}) {
            tab.setGravity(CENTER);
            g.flex(row, tab);
            g.taps.bind(tab, v -> {
                if (!tab.isSelected()) changeProtocol(tab == sftpTab, tab == davTab);
            });
        }
        styleProtocol(smbTab, true);
        styleProtocol(sftpTab, false);
        styleProtocol(davTab, false);
    }

    private void changeProtocol(boolean sftp, boolean web) {
        int direction = (web ? 2 : sftp ? 1 : 0) - (dav ? 2 : ssh ? 1 : 0);
        close();
        clearReusedPassword();
        addresses.load(List.of());
        ssh = sftp;
        auth.protocol();
        dav = web;
        httpWarning.setVisibility(View.GONE);
        host.setHint(dav ? "https://nas.local/dav/" : "nas.local");
        port.setText("");
        styleProtocol(davTab, dav);
        styleProtocol(smbTab, !ssh && !dav);
        styleProtocol(sftpTab, ssh);
        loginMode();
        if (form.isLaidOut()) {
            // 只移动连接卡片，不重建输入框或改变焦点。
            PageMotion.slide(g, connectionCard, direction, false, true);
        }
        port.setHint(dav ? tr(R.string.ui_auto) : String.valueOf(Endpoint.defaultPort(ssh)));
        path = "/";
        folder.setText(tr(R.string.ui_choose_folder));
    }

    // 改换服务器、端口或账号时，不能把旧连接的密码送给新地址。
    private void clearReusedPassword() {
        if (auth != null) auth.addressChanged();
        if (!reusedPassword) return;
        reusedPassword = false;
        password.setText("");
    }

    private void chooseConnection(List<SavedConnection> saved) {
        String[] labels = saved.stream().map(item -> item.label(g)).toArray(String[]::new);
        g.choose(tr(R.string.ui_saved_connections), labels, index -> g.menuDrawable(R.drawable.ic_cloud), i -> {
            var item = saved.get(i);
            g.security.access(item.key(), () -> loadConnection(item, false));
        });
    }

    private void loadConnection(SavedConnection item, boolean editing) {
        if (!active) return;
        if (g.security.locked(item.key())) {
            protectedForm = true;
            g.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        int token = ++generation;
        if (editing) {
            ssh = item.ssh();
            dav = item.endpoint().base() != null;
        }
        showProgress(tr(R.string.ui_loading_settings));
        if (editing) {
            var loading = progress;
            loading.setOnCancelListener(dialog -> {
                if (progress == loading) back();
            });
        }
        g.io.execute(() -> {
            NetworkLogin secret = item.login(g);
            g.runOnUiThread(() -> {
                if (generation != token || !active || g.isDestroyed()) return;
                hideProgress();
                fillConnection(item, secret);
                // 地址和协议的输入监听会重置路径，最后再恢复原目录与封面。
                if (editing) {
                    try {
                        var config = new org.json.JSONArray(item.data());
                        path = config.getString(3);
                        folder.setText(path);
                        coverUri = config.optString(4, "");
                        if (!coverUri.isEmpty() || g.prefs.contains(AlbumCovers.slot(item.key())))
                            coverButton.setText(tr(R.string.ui_album_cover_selected));
                    } catch (org.json.JSONException invalid) {
                        back();
                        g.toast(tr(R.string.ui_could_not_read_album_settings));
                        return;
                    }
                }
                if (secret == null) g.toast(NetworkLogin.usesKey(g, item.key()) ? tr(R.string.ui_select_a_private_key_file) : tr(R.string.ui_enter_password_again));
            });
        });
    }

    private void fillConnection(SavedConnection item, NetworkLogin secret) {
        changeProtocol(item.ssh(), item.endpoint().base() != null);
        fillAddress(item.endpoint());
        addresses.load(item.endpoints());
        user.setText(item.user());
        domainLogin.setChecked(!dav && !ssh && item.user().contains("@") && !item.literal());
        auth.fill(item.key(), secret);
        reusedPassword = secret != null;
        hadPassword = secret == null ? g.prefs.contains(AlbumPasswords.slot(item.key()))
                : secret.identity != null || !secret.password.isEmpty();
        // 旧配置的内容已全部替换，切回普通连接时恢复截图。
        protectedForm = g.security.locked(item.key());
        protectedKey = protectedForm ? item.key() : null;
        if (!protectedForm && !g.security.locked(g.album))
            g.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        form.clearFocus();
    }

    void fillAddress(Endpoint endpoint) {
        host.setText(dav ? endpoint.address(false) : endpoint.host());
        port.setText(dav || endpoint.port() == Endpoint.defaultPort(ssh)
                ? "" : String.valueOf(endpoint.port()));
    }

    private void styleProtocol(TextView tab, boolean selected) {
        tab.setSelected(selected);
        tab.setTextColor(selected ? Screen.BLUE : Screen.MUTED);
        if (selected) ((SlidingRail) tab.getParent()).select(tab);
    }

    void editConfig(String key) {
        for (var item : SavedConnection.destinations(g)) {
            if (!key.equals(item.key())) continue;
            g.generating.stop(key);
            form(item);
            return;
        }
        g.toast(tr(R.string.ui_could_not_read_album_settings));
    }

    void form() {
        form(null);
    }

    private void form(SavedConnection original) {
        String editing = original == null ? null : original.key();
        close();
        active = true;
        hadPassword = false;
        reusedPassword = false;
        dav = ssh = false;
        browseRoot = "/";
        coverUri = "";
        path = "/";
        var scroll = new NetworkFormScroll(g);
        form = g.box(true);
        form.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        var header = g.bar(editing == null ? tr(R.string.ui_add_network_album) : tr(R.string.ui_edit_settings), this::back);
        var saved = editing == null ? SavedConnection.list(g) : List.<SavedConnection>of();
        if (!saved.isEmpty()) {
            var choose = g.label(tr(R.string.ui_saved_connections), 15, true);
            choose.setTextColor(Screen.BLUE);
            choose.setBackground(ViewModes.controlBackground(g));
            choose.setGravity(CENTER);
            choose.setSingleLine();
            choose.setEllipsize(android.text.TextUtils.TruncateAt.END);
            choose.setMaxWidth(g.dp(148));
            g.pad(choose, 14, 0);
            g.taps.bind(choose, v -> chooseConnection(saved));
            header.setPaddingRelative(header.getPaddingStart(), 0, g.dp(Screen.GUTTER), 0);
            header.addView(choose, -2, g.dp(ViewModes.CONTROL_HEIGHT));
        }
        // 标题和已有连接入口固定在滚动区上方，键盘弹出时只压缩输入区。
        form.addView(header, -1, g.dp(Screen.PAGE_HEADER));
        g.flex(form, scroll);
        var panel = card(scroll.body);
        protocolSwitch(panel);
        var connection = connectionCard = g.box(true);
        panel.addView(connection, -1, -2);
        var address = g.box(false);
        var hostColumn = g.box(true);
        address.addView(hostColumn, new LinearLayout.LayoutParams(0, -2, 1));
        var portColumn = g.box(true);
        var lp = new LinearLayout.LayoutParams(g.dp(94), -2);
        lp.setMarginStart(g.dp(12));
        address.addView(portColumn, lp);
        connection.addView(address, -1, -2);
        httpWarning = g.label(tr(R.string.ui_use_https_http_exposes_your_credentials), 13, false);
        httpWarning.setTextColor(AppTheme.color(0xffb3261e, 0xffffa5ac));
        httpWarning.setVisibility(View.GONE);
        connection.addView(httpWarning, -1, -2);
        host = field(hostColumn, tr(R.string.ui_server));
        host.setInputType(
                android.text.InputType.TYPE_CLASS_TEXT
                        | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        port = field(portColumn, tr(R.string.ui_port_label));
        port.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        port.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        var clearError =
                new android.text.TextWatcher() {
                    @Override
                    public void beforeTextChanged(
                            CharSequence s, int start, int count, int after) {}

                    @Override
                    public void onTextChanged(CharSequence s, int start, int before, int count) {}

                    @Override
                    public void afterTextChanged(android.text.Editable s) {
                        if (addresses.updating) return;
                        clearReusedPassword();
                        if (server != null) close();
                        path = "/";
                        if (folder != null) folder.setText(tr(R.string.ui_choose_folder));
                        httpWarning.setVisibility(dav && value(host).regionMatches(true, 0, "http://", 0, 7)
                                ? View.VISIBLE : View.GONE);
                        if (host.getError() != null) host.setError(null);
                        if (port.getError() != null) port.setError(null);
                    }
                };
        host.addTextChangedListener(clearError);
        port.addTextChangedListener(clearError);
        port.setHint(String.valueOf(Endpoint.defaultPort(false)));
        host.setHint("nas.local");
        addresses = new AddressList(this, connection);
        var credentials = scroll.credentials;
        connection.addView(credentials, -1, -2);
        user = field(credentials.first, tr(R.string.ui_username));
        user.setAutofillHints(View.AUTOFILL_HINT_USERNAME);
        domainLogin = new CheckBox(g);
        domainLogin.setText(tr(R.string.ui_use_text_after_as_the_domain));
        domainLogin.setTextColor(Screen.INK);
        domainLogin.setVisibility(View.GONE);
        credentials.options.addView(domainLogin, -1, g.dp(48));
        user.addTextChangedListener(
                new android.text.TextWatcher() {
                    public void beforeTextChanged(
                            CharSequence s, int start, int count, int after) {}

                    public void onTextChanged(CharSequence s, int start, int before, int count) {}

                    public void afterTextChanged(android.text.Editable s) {
                        clearReusedPassword();
                        loginMode();
                    }
                });
        auth = new SftpForm(this, credentials, connection);
        // 凭据变化后不能再用选择目录时的会话读取封面。
        var invalidate = new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(android.text.Editable s) {
                if (s == password.getText()) reusedPassword = false;
                if (active && server != null && picker == null) close();
            }
        };
        password.addTextChangedListener(invalidate);
        user.addTextChangedListener(invalidate);
        domainLogin.setOnCheckedChangeListener((v, checked) -> {
            clearReusedPassword();
            if (active && server != null) close();
        });
        password.setInputType(129);
        password.setSaveEnabled(false);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        var album = card(scroll.body);
        album.addView(scroll.directory, -1, -2);
        folder = link(scroll.directory.first, tr(R.string.ui_choose_folder), R.drawable.ic_folder, () -> {
            NetworkLogin login = auth.login();
            if (login != null) connect(null, login);
        });
        var range = new ScanRange(g, null, editing == null ? 3 : ScanRange.saved(g, editing));
        scroll.directory.second.addView(range.row, -1, -2);
        album.addView(scroll.appearance, -1, -2);
        name = field(scroll.appearance.first, tr(R.string.ui_album_name));
        name.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        coverButton =
                link(
                        scroll.appearance.second,
                        tr(R.string.ui_album_cover),
                        R.drawable.ic_photos,
                        () ->
                                g.startActivityForResult(
                                        new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*"),
                                        80));
        scroll.action.setPadding(0, g.dp(4), 0, g.dp(8));
        scroll.body.addView(scroll.action, -1, -2);
        submit(
                scroll.action,
                editing == null ? tr(R.string.ui_add_to_albums) : tr(R.string.ui_save),
                () -> {
                    Endpoint endpoint = inputEndpoint();
                    if (endpoint == null) return;
                    String label = value(name);
                    if (label.isEmpty()
                            || g.networkNameTaken(label, editing)
                            || (!dav && !ssh && path.equals("/"))) {
                        g.toast(tr(R.string.ui_select_a_folder_and_enter_a));
                        return;
                    }
                    String data =
                            addresses.save(new org.json.JSONArray(
                                            Arrays.asList(
                                                    ssh,
                                                    endpoint.address(ssh),
                                                    value(user),
                                                    path,
                                                    coverUri,
                                                    literalLogin())))
                                    .toString();
                    // 旧名称可再次使用，原相册的凭据和缓存仍绑定在旧标识上。
                    String key = "net:" + label;
                    if (editing != null) key = editing;
                    else if (g.prefs.contains(key)) key = "net:" + java.util.UUID.randomUUID();
                    NetworkLogin login = auth.login();
                    if (login == null) return;
                    String albumKey = key;
                    if (original != null && hadPassword && login.identity == null && login.password.isEmpty()) {
                        g.prompt(tr(R.string.ui_use_a_blank_password), g.label(tr(R.string.ui_saved_credentials_will_be_cleared), 16, false),
                                tr(R.string.ui_use_blank_password), () -> {
                                    saveAlbum(albumKey, label, data, login, range.depth, original);
                                    return true;
                                }, null);
                    } else saveAlbum(key, label, data, login, range.depth, original);
                });
        display(form);
        if (original != null) {
            name.setText(g.title(editing));
            loadConnection(original, true);
        }
    }

    private void loginMode() {
        String text = value(user);
        domainLogin.setVisibility(
                !dav && !ssh && text.contains("@") && !text.contains("\\") ? View.VISIBLE : View.GONE);
    }

    private boolean literalLogin() {
        return !dav && !ssh
                && value(user).contains("@")
                && (value(user).contains("\\") || !domainLogin.isChecked());
    }

    private Endpoint inputEndpoint() {
        Endpoint first = parseEndpoint();
        if (first != null && addresses.duplicate(first)) {
            host.setError(tr(R.string.ui_address_already_exists));
            return null;
        }
        return first;
    }

    Endpoint parseEndpoint() {
        try {
            if (dav) {
                browseRoot = "/";
                return Endpoint.web(value(host), value(port));
            }
            if (ssh) {
                browseRoot = "/";
                return Endpoint.parse(value(host), value(port), true);
            }
            var address = SmbAddress.parse(value(host), value(port));
            browseRoot = address.path();
            if (path.equals("/")) path = browseRoot;
            return address.endpoint();
        } catch (IllegalArgumentException e) {
            EditText target = !value(port).isEmpty() && e instanceof Endpoint.InvalidPort ? port : host;
            target.requestFocus();
            target.setError(e.getMessage());
            return null;
        }
    }

    String value(EditText t) {
        return t.getText().toString().trim();
    }

    boolean coverResult(int r, int result, Intent data) {
        if (r != 80) return false;
        if (result == Activity.RESULT_OK && data != null && coverButton != null) {
            Uri uri = data.getData();
            g.getContentResolver()
                    .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            coverUri = uri.toString();
            coverButton.setText(tr(R.string.ui_album_cover_selected));
        }
        return true;
    }

    Uri cover(String key) {
        try {
            String selected = g.prefs.getString(AlbumCovers.slot(key), null);
            if (selected != null) return Uri.fromFile(AlbumCovers.chosen(g, cacheScope(key), selected));
            String uri = config(key).getString(4);
            return uri.isEmpty() ? Uri.fromFile(NetworkCover.file(g, cacheScope(key))) : Uri.parse(uri);
        } catch (Exception e) {
            return null;
        }
    }

    org.json.JSONArray config(String key) throws Exception {
        return new org.json.JSONArray(g.prefs.getString(key, ""));
    }

    private void saveAlbum(String key, String label, String data, NetworkLogin secret, int depth, SavedConnection original) {
        String editing = original == null ? null : original.key();
        int token = ++generation;
        showProgress(tr(R.string.ui_saving_album));
        g.io.execute(
                () -> {
                    String sealed = null;
                    try {
                        secret.validate();
                        sealed = secret.seal(key, data);
                    } catch (Exception failure) {
                        // 新建密码相册时仍允许仅保存地址，编辑已有配置或导入私钥则保留原值。
                        if (original != null || secret.identity != null) {
                            String message = failure instanceof SftpIdentity.Invalid
                                    ? failure.getMessage() : tr(R.string.ui_cannot_save_credentials_securely);
                            g.runOnUiThread(() -> {
                                if (token != generation || g.isDestroyed()) return;
                                hideProgress();
                                g.toast(message);
                            });
                            return;
                        }
                    }
                    String value = sealed;
                    g.runOnUiThread(
                            () -> {
                                if (token != generation || g.isDestroyed()) return;
                                hideProgress();
                                if ((original == null && g.prefs.contains(key)) || g.networkNameTaken(label, editing)) {
                                    g.toast(tr(R.string.ui_album_name_already_exists));
                                    return;
                                }
                                if (original != null && !original.data().equals(g.prefs.getString(key, null))) {
                                    g.toast(tr(R.string.ui_save_failed_previous_settings_kept));
                                    return;
                                }
                                var edit = g.prefs.edit().putString(key, data)
                                        .putInt(DirectoryScan.preference(key), depth);
                                boolean changed = original != null && AlbumSource.update(g, edit, original, data);
                                String oldScope = changed ? cacheScope(key) : null;
                                if (original != null && !original.data().equals(data)) NetworkLearning.forget(g, key);
                                if (original == null || changed) edit.putLong("latest:" + key, latestEntry);
                                if (original != null) {
                                    edit.putString("albumName:" + key, label);
                                    edit.putBoolean(SavedConnection.PREFIX + key, true);
                                    if (changed) edit.remove(AlbumCovers.slot(key));
                                } else if (!key.equals("net:" + label)) edit.putString("albumDefault:" + key, label);
                                if (value == null && secret.remember) g.toast(tr(R.string.ui_password_not_saved_enter_it_next));
                                secret.store(edit, key, value);
                                edit.apply();
                                if (key.equals(g.prefs.getString(Backup.TARGET, null))) {
                                    BackupRetry.now(g.prefs);
                                    if (changed) VaultBackup.clear(g.prefs.edit()).putString(Backup.SESSION,
                                            java.util.UUID.randomUUID().toString()).apply();
                                    Backup.changed(g);
                                }
                                if (changed) {
                                    g.albums.remove(key);
                                    g.discardNetworkCache(oldScope);
                                }
                                if (coverUri.isEmpty() && (original == null || changed)) {
                                    NetworkCover.create(g, key, data, secret, server, coverEntry);
                                    server = null;
                                }
                                back();
                            });
                });
    }

    private boolean loadingAlbum;
    final ScanDisplay display;
    private volatile DirectoryScan scan;
    private String recentScope;
    private int recentDepth;
    private long revisitAt;
    private final Runnable revisit = this::resumeScan;
    volatile String readingAlbum;
    final AlbumFolders folders = new AlbumFolders();
    final FolderPreview folderPreview = new FolderPreview();
    private boolean scanVisible;
    private String albumError;

    // 先切换到相册页，返回时沿用相册关闭逻辑使未完成的请求失效。
    private void beginAlbum(String key) {
        display.reset();
        folderPreview.enter();
        readingAlbum = key;
        g.updateReadPriority();
        loadingAlbum = true;
        g.album = key;
        g.albums.remove(key);
        folders.children = List.of();
        g.renderFolder(null);
    }

    private void failAlbum(String message) {
        if (folders.inside()) loadingAlbum = false;
        else close();
        albumError = message;
        g.render();
    }

    void attachEmptyAlbum(LinearLayout body, String key) {
        var panel = g.box(true);
        panel.setGravity(CENTER);
        g.pad(panel, 24, 12);
        if (loadingAlbum) {
            var spinner = new ProgressBar(g);
            spinner.setContentDescription(tr(R.string.ui_loading_album));
            panel.addView(spinner, g.dp(32), g.dp(32));
        } else {
            var message = g.label(albumError == null ? tr(R.string.ui_no_photos_or_videos) : albumError, 16, false);
            message.setGravity(CENTER);
            message.setTextColor(Screen.MUTED);
            panel.addView(message, -1, -2);
            var retry = g.label(albumError == null ? tr(R.string.ui_refresh) : tr(R.string.ui_retry), 16, true);
            retry.setGravity(CENTER);
            retry.setTextColor(Screen.BLUE);
            g.taps.bind(retry, v -> {
                if (folders.inside()) readFolder(key);
                else open(key);
            });
            panel.addView(retry, g.dp(112), g.dp(52));
        }
        g.flex(body, panel);
    }

    void open(String key) {
        if (!g.prefs.contains(AlbumPasswords.slot(key))) editLogin(key);
        else connect(key, null);
    }

    void editLogin(String key) {
        keys.prompt(key, g.title(key), tr(R.string.ui_connect), login -> connect(key, login));
    }

    private void connect(String key, NetworkLogin entered) {
        try {
            List<Endpoint> endpoints;
            String login;
            boolean literal;
            if (key == null) {
                Endpoint endpoint = inputEndpoint();
                if (endpoint == null) return;
                endpoints = addresses.all(endpoint);
                login = value(user);
                literal = literalLogin();
            } else {
                var config = config(key);
                ssh = config.getBoolean(0);
                endpoints = AddressList.read(config);
                dav = endpoints.get(0).base() != null;
                login = config.getString(2);
                literal = config.optBoolean(5, false);
                path = config.getString(3);
            }
            String data = key == null ? null : g.prefs.getString(key, null);
            String root = path;
            boolean protocol = ssh;
            close();
            int token = generation;
            Server next = server = new Server(endpoints, literal, key);
            if (key == null) {
                var insets = form.getWindowInsetsController();
                if (insets != null) insets.hide(WindowInsets.Type.ime());
                picker = new DirectoryPicker(g, ssh || dav, browseRoot,
                        dir -> list(null, dir, null, null),
                        selected -> {
                            path = selected;
                            folder.setText(selected);
                            picker.dismiss();
                            picker = null;
                        }, this::close);
            } else {
                beginAlbum(key);
                g.io.execute(g.thumbnails::open);
            }
            // 预读仅与登录并行，凭据和根目录验证成功后才能展示。
            WarmIndex warm = key == null || folders.inside() ? null : new WarmIndex(key, ssh);
            transfers()
                    .execute(
                            () -> {
                                NetworkLogin secret = entered == null ? NetworkLogin.read(g, key, data) : entered;
                                if (secret == null) {
                                    g.runOnUiThread(() -> {
                                        if (token != generation || g.isDestroyed()) return;
                                        failAlbum(tr(R.string.ui_credentials_expired_sign_in_again));
                                        editLogin(key);
                                    });
                                    return;
                                }
                                List<Server.Entry> initial;
                                try {
                                    initial = next.openAlbum(g, protocol, login, secret, root);
                                } catch (Exception e) {
                                    next.close();
                                    report(token, e, root);
                                    return;
                                }
                                g.runOnUiThread(
                                        () -> {
                                            if (token == generation && !g.isDestroyed())
                                                list(key, root, entered, data, initial, warm);
                                            else new Thread(next::close).start();
                                        });
                            });
        } catch (Exception e) {
            g.toast(tr(R.string.ui_check_server_details));
        }
    }

    // 等待面板仅用于表单内的配置读取与保存。
    private void showProgress(String message) {
        if (progress == null) {
            var dialog = progress = g.sheet();
            var body = g.sheetBody(dialog, dav ? "WebDAV" : ssh ? "SFTP" : "SMB");
            var row = g.box(false);
            g.pad(row, 20, 0);
            row.addView(new ProgressBar(g), g.dp(24), g.dp(24));
            status = g.label(message, 16, false);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            g.pad(status, 14, 0);
            g.flex(row, status);
            body.addView(row, -1, g.dp(60));
            var cancel = g.label(tr(R.string.ui_cancel), 16, true);
            cancel.setGravity(CENTER);
            cancel.setTextColor(Screen.BLUE);
            g.taps.bind(cancel, v -> dialog.cancel());
            body.addView(cancel, -1, g.dp(48));
            dialog.setOnCancelListener(
                    d -> {
                        if (progress != dialog) return;
                        close();
                    });
            dialog.present(body, true);
        } else status.setText(message);
    }

    private void hideProgress() {
        if (progress != null) progress.dismiss();
        progress = null;
        status = null;
    }

    // 保留协议错误的类别，不在界面或日志中暴露服务器地址和登录信息。
    static String failure(Exception error, boolean listing) {
        for (Throwable e = error; e != null; e = e.getCause()) {
            if (e instanceof SftpIdentity.Invalid) return e.getMessage();
            if (e instanceof WebDav.Failure) return e.getMessage();
            if (e instanceof javax.net.ssl.SSLException) return tr(R.string.ui_https_verification_failed_check_the_certificate);
            if (e instanceof jcifs.smb.SmbAuthException
                    || (e instanceof com.jcraft.jsch.JSchException
                            && String.valueOf(e.getMessage()).startsWith("Auth ")))
                return tr(R.string.ui_sign_in_failed_check_your_account);
            if (e instanceof java.net.UnknownHostException) return tr(R.string.ui_server_not_found_check_the_address);
            if (e instanceof java.net.ConnectException
                    || e instanceof java.net.SocketTimeoutException
                    || e instanceof java.net.NoRouteToHostException) return tr(R.string.ui_cannot_connect_check_the_address_and);
        }
        return listing ? tr(R.string.ui_cannot_read_folder_check_connection_and) : tr(R.string.ui_connection_failed_check_protocol_address_and);
    }

    private void report(int token, Exception error, String directory) {
        g.runOnUiThread(
                () -> {
                    if (token != generation || g.isDestroyed()) return;
                    if (loadingAlbum) {
                        failAlbum(ssh || dav ? failure(error, directory != null)
                                : SmbFailure.describe(error, "/".equals(directory)).hint());
                        return;
                    }
                    if (picker != null && !picker.restore()) close();
                    if (ssh || dav) {
                        g.toast(failure(error, directory != null));
                        return;
                    }
                    boolean root = "/".equals(directory);
                    var reason = SmbFailure.describe(error, root);
                    String stage = directory == null ? tr(R.string.ui_initialize) : root ? tr(R.string.ui_list_shares) : tr(R.string.ui_read_folder);
                    if (error instanceof SmbShares.PipeFailure) stage = tr(R.string.ui_connect_to_share);
                    String summary = reason.summary(stage);
                    String chain = SmbFailure.chain(error);
                    android.util.Log.w("SPicture.SMB", summary + " · " + chain);
                    var dialog = g.sheet();
                    var body = g.sheetBody(dialog, tr(R.string.ui_smb_connection_failed));
                    var hint = g.label(reason.hint(), 16, false);
                    g.pad(hint, 20, 8);
                    body.addView(hint, -1, -2);
                    var diagnostic = g.label(summary + "\n" + chain, 14, false);
                    diagnostic.setTextColor(Screen.MUTED);
                    diagnostic.setTextIsSelectable(true);
                    g.pad(diagnostic, 20, 12);
                    diagnostic.setVisibility(View.GONE);
                    var details = g.label(tr(R.string.ui_show_details), 15, true);
                    details.setTextColor(Screen.BLUE);
                    g.pad(details, 20, 0);
                    details.setMinHeight(g.dp(48));
                    g.feedback(details);
                    g.taps.bind(details, v -> {
                        boolean show = diagnostic.getVisibility() != View.VISIBLE;
                        diagnostic.setVisibility(show ? View.VISIBLE : View.GONE);
                        details.setText(show ? tr(R.string.ui_hide_details) : tr(R.string.ui_show_details));
                    });
                    body.addView(details, -1, -2);
                    body.addView(diagnostic, -1, -2);
                    g.showScrollable(dialog, body);
                });
    }

    String cacheScope(String key) {
        return AlbumSource.scope(g, key);
    }

    private final class WarmIndex {
        final String scope;
        final int depth;
        final long ticket = CacheCleanup.revision();
        final java.util.concurrent.FutureTask<DirectoryIndex.Snapshot> task;

        WarmIndex(String key, boolean sftp) {
            scope = cacheScope(key);
            depth = ScanRange.saved(g, key);
            task = new java.util.concurrent.FutureTask<>(() -> DirectoryIndex.read(g, scope, depth, sftp));
            if (depth != 0) g.io.execute(task);
        }

        DirectoryIndex.Snapshot read(DirectoryScan scan) {
            if (scan.depth == 0 || depth != scan.depth || !scope.equals(scan.scope)) return null;
            try {
                task.run();
                var snapshot = task.get();
                return CacheCleanup.current(ticket) ? snapshot : null;
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException ignored) {
                // 缓存不可用时沿用正常扫描。
            }
            return null;
        }
    }

    private void list(String key, String dir, NetworkLogin entered, String data) {
        list(key, dir, entered, data, null, null);
    }

    private void list(String key, String dir, NetworkLogin entered, String data, List<Server.Entry> initial, WarmIndex warm) {
        int token = ++generation;
        Server current = server;
        String message = !dav && !ssh && "/".equals(dir) ? tr(R.string.ui_listing_shares) : tr(R.string.ui_reading_folder);
        if (picker != null) picker.loading(message);
        DirectoryScan session = key == null ? null : new DirectoryScan(key, cacheScope(key), data,
                current, token, dir, folders.inside() ? 0 : ScanRange.saved(g, key));
        transfers()
                .execute(
                        () -> {
                            List<Server.Entry> entries;
                            try {
                                entries = initial == null ? current.list(dir) : initial;
                            } catch (Exception e) {
                                report(token, e, dir);
                                return;
                            }
                            // 补录或更换凭据时，只在目录实际读取成功后替换旧密文。
                            String sealed = null;
                            if (key != null && entered != null && entered.remember) {
                                try {
                                    sealed = entered.seal(key, data);
                                } catch (Exception ignored) {
                                }
                            }
                            if (session != null) {
                                session.restore(warm == null ? DirectoryIndex.read(g, session.scope, session.depth,
                                        session.server.sftp()) : warm.read(session));
                                if (session.cached != null) {
                                    session.order = AlbumOrder.current(g, key);
                                    session.ordered = session.order.forDisplay(session.cached.items());
                                }
                                session.collect(dir, session.parse(dir, entries));
                            }
                            String updated = sealed;
                            g.runOnUiThread(
                                    () -> {
                                        if (token != generation || g.isDestroyed()) return;
                                        if (data != null
                                                && !data.equals(g.prefs.getString(key, null))) {
                                            failAlbum(tr(R.string.ui_album_settings_changed));
                                            return;
                                        }
                                        if (key != null && entered != null && entered.remember) {
                                            if (updated == null) g.toast(tr(R.string.ui_credentials_not_saved));
                                            else {
                                                var edit = g.prefs.edit();
                                                entered.store(edit, key, updated);
                                                edit.apply();
                                                if (key.equals(g.prefs.getString(Backup.TARGET, null))) {
                                                    BackupRetry.now(g.prefs);
                                                    BackupJob.request(g);
                                                }
                                            }
                                        }
                                        if (key == null) {
                                            latestEntry = 0;
                                            for (var entry : entries)
                                                latestEntry = Math.max(latestEntry, entry.time());
                                            coverEntry = NetworkCover.coverEntry(entries);
                                            picker.show(dir, entries);
                                            return;
                                        }
                                        if (!folders.inside()) path = dir;
                                        if (password != null) password.setText("");
                                        scan = session;
                                        // 只合并短时间内的重复打开，根目录变化和手动刷新立即复核。
                                        if (session.cached != null && !session.changed && recentDepth == session.depth
                                                && session.scope.equals(recentScope) && session.hasNext()
                                                && revisitAt > SystemClock.uptimeMillis()) {
                                            session.pace.revisitAt = revisitAt;
                                            g.root.postDelayed(revisit, Math.max(1, revisitAt - SystemClock.uptimeMillis()));
                                        }
                                        display.begin(session);
                                        resumeScan();
                                    });
                        });
    }

    // 下拉只更新当前浏览范围，不重建连接，也不清空父目录栈。
    boolean refreshAlbum(PullRefresh pull) {
        if (fileOperation != null) return false;
        if (loadingAlbum) {
            if (scan == null || scan.pace.revisitAt == 0) return false;
            g.root.removeCallbacks(revisit);
            scan = null;
            loadingAlbum = false;
        }
        String key = g.album;
        if (server == null) {
            open(key);
            return false;
        }
        String directory = folders.inside() ? folders.path() : path;
        int depth = folders.inside() ? 0 : ScanRange.saved(g, key);
        var session = new DirectoryScan(key, cacheScope(key), g.prefs.getString(key, null),
                server, generation, directory, depth);
        session.manual = true;
        var displayed = List.copyOf(g.albums.getOrDefault(key, g.photos));
        session.indexedFolders = List.copyOf(folders.children);
        transfers().execute(() -> {
            if (pull.detached() || session.token != generation) return;
            try {
                session.remember(displayed);
                session.collect(directory, session.parse(directory, session.server.list(directory)));
                g.runOnUiThread(() -> {
                    if (pull.detached() || g.isDestroyed()) return;
                    pull.finish(true);
                    applyRefresh(pull, session);
                });
            } catch (Exception unavailable) {
                g.runOnUiThread(() -> {
                    if (pull.detached() || g.isDestroyed() || session.token != generation) return;
                    pull.finish(false);
                    g.toast(tr(R.string.ui_refresh_failed_previous_list_kept));
                });
            }
        });
        return true;
    }

    private void applyRefresh(PullRefresh pull, DirectoryScan session) {
        if (pull.detached() || g.isDestroyed() || session.token != generation
                || !session.key.equals(g.album) || g.viewer != null || g.selection.active
                || fileOperation != null || !Objects.equals(session.data, g.prefs.getString(session.key, null))) return;
        // 下拉刷新保留原列表，避免先缩回根目录再展开。
        albumError = null;
        retry(session);
    }

    void retry(DirectoryScan session) {
        if (generation != session.token || !session.key.equals(g.album)) return;
        scan = session;
        loadingAlbum = true;
        albumError = null;
        display.begin(session);
        resumeScan();
    }

    void openFolder(String directory) {
        if (server == null || g.selection.active
                || folders.children.stream().noneMatch(c -> c.path().equals(directory))) return;
        // 缓存目录可直接进入，旧页面尚未返回的请求按代次丢弃。
        scan = null;
        folders.enter(g, directory);
        readFolder(g.album);
    }

    private void readFolder(String key) {
        previews.clear();
        albumError = null;
        beginAlbum(key);
        list(key, folders.path(), null, g.prefs.getString(key, null));
    }

    boolean upFolder() {
        if (!folders.inside()) return false;
        // 返回后忽略尚未送达的子目录读取结果。
        generation++;
        previews.clear();
        scan = null;
        loadingAlbum = false;
        albumError = null;
        display.reset();
        folderPreview.enter();
        folders.back(g);
        return true;
    }

    // 仅切换扫描范围时复用当前连接，不重新验证密码。
    void refreshScope(String key) {
        folders.clear();
        if (server == null || (loadingAlbum && scan == null)) {
            open(key);
            return;
        }
        scan = null;
        previews.clear();
        albumError = null;
        beginAlbum(key);
        list(key, path, null, g.prefs.getString(key, null));
    }

    void setScanVisible(boolean visible) {
        scanVisible = visible;
        previews.visible(visible);
        if (visible && scan != null) g.root.post(this::resumeScan);
    }

    boolean scanning() {
        return scan != null;
    }

    // 详情和多选期间只收集在途结果，不改变列表下标。SFTP 始终串行使用原通道。
    void resumeVisible(Tiles tiles) {
        var session = scan;
        if (session == null || g.grid.getAdapter() != tiles) return;
        for (int i = 0; i < g.grid.getChildCount(); i++) {
            int row = g.grid.getChildAdapterPosition(g.grid.getChildAt(i));
            if (row < 0 || row >= tiles.rows.size()) continue;
            int index = tiles.rows.get(row).index();
            if (index >= 0) session.prefer(g.photos.get(index).path);
        }
        resumeScan();
    }

    void resumeScan() {
        var session = scan;
        if (!scanVisible || fileOperation != null || session == null || session.reading
                || g.viewer != null || g.selection.active || !session.key.equals(g.album)
                || session.token != generation || g.isDestroyed()) return;
        var pace = session.pace;
        if (pace.revisitAt > SystemClock.uptimeMillis()) return;
        pace.revisitAt = 0;
        boolean moving = g.grid != null && g.grid.getScrollState() != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE;
        if (session.result != null) {
            if (!moving) finishScan(session);
            return;
        }
        // 最后一页直接参加最终排序，避免先展示一次未排序的列表又立即重绑。
        if (!moving && (session.hasNext() || pace.running > 0)) display.append(session, false);
        // 滑动期间只接收在途结果，停稳后优先补齐可见分支。
        if (moving && session.hasNext()) return;
        int limit = pace.limit(session.server.parallelDirectories(), previews.videoPriority());
        while (session.hasNext() && pace.running < limit) {
            String dir = session.next();
            pace.running++;
            transfers().readDirectory(() -> readChild(session, dir));
        }
        if (pace.running == 0) completeScan(session);
    }

    private void readChild(DirectoryScan session, String dir) {
        if (scan != session || session.token != generation || g.isDestroyed()) return;
        long start = SystemClock.uptimeMillis();
        DirectoryScan.Page page = null;
        try {
            page = session.parse(dir, session.server.list(dir));
        } catch (Exception unavailable) {
            // 单个目录失败不阻塞其他分支，保留原有重试入口。
        }
        var result = page;
        long elapsed = SystemClock.uptimeMillis() - start;
        g.runOnUiThread(() -> {
            if (scan != session || generation != session.token || g.isDestroyed()) return;
            session.pace.finished(elapsed, result != null);
            session.collect(dir, result);
            resumeScan();
        });
    }

    private void completeScan(DirectoryScan session) {
        session.reading = true;
        boolean checkCover = folders.inside() && session.depth == 0 && !session.incomplete;
        var order = AlbumOrder.current(g, session.key);
        int columns = g.grid.getAdapter() instanceof Tiles tiles ? tiles.columns : 2;
        int width = Math.max(1, g.grid.getWidth() / columns - g.dp(6));
        boolean atTop = session.depth > 0 && PhotoAnchor.atTop(g.grid) && !g.search.filtering();
        var first = atTop ? new ArrayList<>(g.photos.subList(0, Math.min(g.photos.size(), columns * 3))) : List.<Media>of();
        transfers().execute(() -> {
            var result = session.snapshot();
            var ordered = session.changed || session.incomplete
                    ? order.forDisplay(result.items()) : result.items();
            if (atTop && session.changed && scan == session && !ordered.isEmpty()
                    && !first.equals(ordered.subList(0, Math.min(ordered.size(), columns * 3))))
                MediaLoad.prepareFirstRows(g, ordered, width, Math.min(12, columns * 3));
            RandomFolderCover.rememberChildren(g, session.scope, result.folders());
            Runnable cover = checkCover ? FolderPreview.check(g, session, result.items()) : null;
            g.runOnUiThread(() -> {
                if (scan != session || generation != session.token || g.isDestroyed()) return;
                if (cover != null) cover.run();
                session.order = order;
                session.ordered = ordered;
                session.result = result;
                session.reading = false;
                resumeScan();
            });
        });
    }

    private void finishScan(DirectoryScan session) {
        scan = null;
        loadingAlbum = false;
        var result = session.result;
        var items = result.items();
        if (session.depth > 0 && !session.incomplete) {
            recentScope = session.scope;
            recentDepth = session.depth;
            revisitAt = SystemClock.uptimeMillis() + 4000;
        }
        // 分层浏览时只看到了部分文件，不能把其他目录的缩略图当作已删除。
        g.thumbnails.schedule(g.io, session.scope, items,
                session.depth == ScanRange.ALL && !session.incomplete, Set.copyOf(session.listed));
        if (!folders.inside()) {
            long latest = items.isEmpty() ? 0 : items.get(0).time;
            for (var child : result.folders()) latest = Math.max(latest, child.time());
            if (!session.incomplete)
                g.prefs.edit().putLong("latest:" + session.key, latest).apply();
            String root = path;
            var snapshot = List.copyOf(items);
            var index = new DirectoryIndex.Snapshot(snapshot, List.copyOf(result.folders()));
            g.io.execute(() -> {
                if (session.changed) DirectoryIndex.save(g, session, index);
                retryCover(session, root, snapshot);
            });
        }
        if (session.incomplete) {
            if (items.isEmpty()) albumError = tr(R.string.ui_some_subfolders_are_unavailable);
            else g.toast(tr(R.string.ui_skipped_unreadable_subfolders));
        }
        display.finish(session, result);
    }

    // 使用相对路径匹配封面，避免不同子目录的同名文件互相覆盖。
    private void retryCover(DirectoryScan session, String root, List<Media> items) {
        if (generation != session.token) return;
        String key = session.key;
        String slot = AlbumCovers.slot(key);
        String selected = g.prefs.getString(slot, null);
        Media candidate = null;
        File target = NetworkCover.file(g, session.scope);
        if (selected != null) {
            File chosen = AlbumCovers.chosen(g, session.scope, selected);
            String wanted = root + selected;
            for (var item : items) {
                if (wanted.equals(item.remote)) {
                    candidate = item;
                    target = chosen;
                    break;
                }
            }
            if (candidate == null) {
                if (session.incomplete) return;
                if (selected.contains("/") && session.depth != ScanRange.ALL) {
                    if (!chosen.exists()) restoreNestedCover(session, root, selected, chosen);
                    return;
                }
                if (!selected.equals(g.prefs.getString(slot, null))) return;
                g.prefs.edit().remove(slot).apply();
                chosen.delete();
            }
        }
        if (target.exists()) return;
        if (candidate == null) {
            try {
                if (!new org.json.JSONArray(session.data).getString(4).isEmpty()) return;
            } catch (org.json.JSONException ignored) {
                return;
            }
            for (var item : items) {
                if (item.removed) continue;
                if (candidate == null) candidate = item;
                if (!item.video()) {
                    candidate = item;
                    break;
                }
            }
            if (candidate != null) {
                candidate.autoCoverAlbum = key;
                if (NetworkCover.usePreview(g, candidate)) return;
                Media pending = candidate;
                g.runOnUiThread(() -> {
                    if (generation == session.token && !g.isDestroyed() && !pending.removed
                            && !g.prefs.contains(slot)) previews.requestCover(pending);
                });
                return;
            }
        }
        if (candidate == null) return;
        var entry = new Server.Entry(candidate.name, false, candidate.time, candidate.size);
        Media source = candidate;
        if (NetworkCover.write(g, session.server, candidate.path, entry, target,
                () -> source.removed || generation != session.token))
            NetworkCover.publish(g, key, session.data, target);
    }

    // 仅沿手选路径恢复封面，不递归扫描其他目录，也不跨越符号链接。
    private void restoreNestedCover(DirectoryScan session, String root, String relative, File chosen) {
        String dir = root;
        String[] parts = relative.split("/");
        try {
            for (int i = 0; i < parts.length; i++) {
                if (generation != session.token || previews.paused()) return;
                String name = parts[i];
                Server.Entry match = null;
                for (var entry : session.server.list(dir))
                    if (entry.name().equals(name)) {
                        match = entry;
                        break;
                    }
                if (match == null) return;
                if (i + 1 < parts.length) {
                    if (!match.directory() || !session.server.canDescend(name)) return;
                    dir += name + "/";
                } else if (!match.directory() && match.mime() != null
                        && NetworkCover.write(g, session.server, dir, match, chosen,
                                () -> generation != session.token)) {
                    NetworkCover.publish(g, session.key, session.data, chosen);
                }
            }
        } catch (Exception unavailable) {
            // 服务器暂不可用时保留选择，下次进入相册再试。
        }
    }

    // 系统文件选择器会让活动进入后台。隐藏受保护的表单，返回后重新验证才能继续。
    void pauseForm() {
        if (!active || !protectedForm) return;
        if (!keys.picking() || protectedKey == null) {
            back();
            return;
        }
        var page = form;
        var gate = g.box(true);
        gate.addView(g.bar(tr(R.string.ui_edit_settings), this::back), -1, g.dp(Screen.PAGE_HEADER));
        submit(gate, tr(R.string.ui_verify_identity), () -> g.security.access(protectedKey, () -> {
            if (active && form == page) display(page);
        }));
        display(gate);
    }

    void back() {
        active = false;
        protectedForm = false;
        protectedKey = null;
        if (auth != null) auth.release();
        auth = null;
        if (password != null) password.setText("");
        form = null;
        connectionCard = null;
        close();
        g.render();
        PageMotion.page(g, g.root.getChildAt(0), true);
    }

    Runnable fetch(Media m, Runnable done, Runnable failed) {
        return fetch(m, done, failed, false);
    }

    Runnable fetch(Media m, Runnable done, Runnable failed, boolean ahead) {
        return fetch(m, done, failed, ahead, null, 1);
    }

    Runnable fetch(Media m, Runnable done, Runnable failed, boolean ahead,
            java.util.function.IntConsumer progress, int width) {
        if (server == null) {
            failed.run();
            return () -> {};
        }
        return transfers().fetch(server, m, done, failed, ahead, progress, width);
    }

    private AppSheet fileOperation;

    private TextView fileProgress(String title) {
        display.reset();
        return operationSheet(title);
    }

    private TextView operationSheet(String title) {
        fileOperation = g.sheet();
        fileOperation.setCancelable(false);
        fileOperation.getBehavior().setDraggable(false);
        var message = g.label(title, 16, true);
        message.setGravity(CENTER);
        g.pad(message, 20, 24);
        var body = g.box(true);
        body.addView(message, -1, -2);
        fileOperation.present(body, true);
        return message;
    }

    // 旧路径不再有效，取消下载和预览，并清掉以旧路径为标识的缓存。
    Set<String> discardFiles(Set<Media> removed) {
        var ids = new HashSet<String>();
        String scope = removed.iterator().next().scope;
        for (var item : removed) {
            ids.add(item.thumbnailId());
            File file = RemoteActions.localFile(g, item);
            if (file != null) DownloadCache.discard(g, file);
        }
        g.runOnUiThread(() -> {
            if (g.isDestroyed()) return;
            folderPreview.enter();
            previews.discard(removed);
            if (downloads != null) downloads.discard(removed);
            if (g.floatingViewer != null && ids.contains(g.floatingViewer.m.thumbnailId()))
                g.floatingViewer.m.removed = true;
        });
        DirectoryIndex.remove(g, scope);
        g.thumbnails.removeItems(scope, ids);
        DownloadCache.remove(g, scope, ids);
        return ids;
    }

    void renameFolder(String directory, String name) {
        var old = folders.children.stream().filter(c -> c.path().equals(directory)).findFirst().orElse(null);
        if (old == null || server == null || fileOperation != null || g.selection.active) return;
        String key = g.album, root = path, scope = cacheScope(key);
        Server current = server;
        int token = generation;
        operationSheet(tr(R.string.ui_renaming_folder));
        transfers().execute(() -> {
            String target;
            try {
                if (token != generation || g.isDestroyed()) return;
                target = current.renameFolder(root, directory, name);
            } catch (Exception failure) {
                String error = failure instanceof java.nio.file.FileAlreadyExistsException
                        ? tr(R.string.ui_file_or_folder_name_already_exists) : failure instanceof IllegalArgumentException
                        ? tr(R.string.ui_name_unsupported_by_server) : tr(R.string.ui_rename_status_unknown_refresh_the_folder);
                g.runOnUiThread(() -> finishFolder(token, old, null, error));
                return;
            }
            String label = name + old.name().substring(AlbumFolders.name(directory).length());
            var next = new AlbumFolders.Child(target, label, old.time());
            try {
                DirectoryIndex.remove(g, scope);
                FolderPreview.renamed(g, scope, directory, target);
                NetworkCover.folderRenamed(g, key, root, scope, directory, target);
            } finally {
                g.runOnUiThread(() -> finishFolder(token, old, next, tr(R.string.ui_folder_renamed)));
            }
        });
    }

    private void finishFolder(int token, AlbumFolders.Child old, AlbumFolders.Child next, String message) {
        if (g.isDestroyed() || token != generation) return;
        if (fileOperation != null) fileOperation.dismiss();
        fileOperation = null;
        if (next != null) display.renamed(old.path(), next);
        g.toast(message);
        resumeScan();
    }

    void rename(Media item, String name) {
        String key = g.album;
        Server current = server;
        String root = path;
        if (fileOperation != null || current == null || key == null || g.viewer == null
                || g.viewer.m != item || !item.scope.equals(cacheScope(key))
                || !g.albums.getOrDefault(key, List.of()).contains(item)) {
            g.toast(tr(R.string.ui_reopen_the_network_album));
            return;
        }
        // 先释放视频播放器的文件句柄，避免 SMB 共享拒绝改名。
        int token = ++generation;
        g.viewer.close();
        scan = null;
        loadingAlbum = false;
        fileProgress(tr(R.string.ui_renaming));
        transfers().execute(() -> {
            if (token != generation || g.isDestroyed()) return;
            Server.Entry entry;
            try {
                current.discard(item);
                entry = current.renameFile(item, root, name);
            } catch (Exception error) {
                g.runOnUiThread(() -> finishRename(token, key, item, null, error));
                return;
            }
            var next = new Media(null, entry.name(), item.path, item.mime, entry.time(),
                    entry.size(), item.width, item.height, false, false);
            next.remote = item.path + entry.name();
            next.scope = item.scope;
            next.remoteTag = entry.tag();
            next.duration = item.duration;
            next.previewRatio = item.previewRatio;
            next.autoCoverAlbum = item.autoCoverAlbum;
            item.removed = true;
            item.autoCoverAlbum = null;
            try {
                FolderPreview.changed(g, item, next);
                NetworkCover.renamed(g, key, root, item, next);
                discardFiles(Set.of(item));
            } finally {
                // 服务器已完成改名，缓存清理失败也要更新列表。
                g.runOnUiThread(() -> finishRename(token, key, item, next, null));
            }
        });
    }

    private void finishRename(int token, String key, Media old, Media next, Exception error) {
        if (g.isDestroyed() || token != generation) return;
        if (fileOperation != null) fileOperation.dismiss();
        fileOperation = null;
        if (error != null) {
            if (key.equals(g.album)) g.render();
            if (error instanceof java.nio.file.FileAlreadyExistsException) g.toast(tr(R.string.ui_name_in_use_or_original_changed));
            else if (error instanceof RemoteActions.Changed) g.toast(tr(R.string.ui_cannot_verify_original_refresh_the_album));
            else if (error instanceof IllegalArgumentException) g.toast(tr(R.string.ui_name_unsupported_by_server));
            else g.toast(tr(R.string.ui_rename_status_unknown_refresh_the_album));
            return;
        }
        var files = new ArrayList<>(g.albums.getOrDefault(key, List.of()));
        int index = files.indexOf(old);
        if (index >= 0) files.set(index, next);
        g.albums.put(key, files);
        if (key.equals(g.album)) g.render();
        g.toast(tr(R.string.ui_rename_complete));
    }


    void confirmDelete(Media item) {
        confirmDelete(List.of(item));
    }

    void confirmDelete(List<Media> items) {
        confirmDelete(items, null);
    }

    void confirmDelete(List<Media> items, String destination) {
        prepareDelete(items, destination, false);
    }

    // 整批加密并回读校验通过后，再询问是否删除服务器原件。
    void confirmEncryptedSourceDeletion(List<Media> items) {
        prepareDelete(items, null, true);
    }

    boolean containsFiles(String key, List<Media> items) {
        var available = new HashSet<>(g.albums.getOrDefault(key, List.of()));
        String scope = cacheScope(key);
        return items.stream().allMatch(item -> scope.equals(item.scope) && available.contains(item));
    }

    // 防止操作前启动的扫描把已移走的项目重新写回列表。
    void stopScanForRemoval() {
        scan = null;
        loadingAlbum = false;
    }

    private void prepareDelete(List<Media> items, String destination, boolean encrypted) {
        boolean copied = destination != null;
        if (items.isEmpty()) return;
        String key = g.album;
        var current = server;
        int token = generation;
        String dir = path;
        boolean batch = g.selection.active;
        if (fileOperation != null || current == null || key == null || !key.startsWith("net:")) return;
        if (!containsFiles(key, items)) {
            g.toast(tr(R.string.ui_reopen_the_network_album));
            return;
        }
        Runnable remove = () -> {
            if (fileOperation != null || token != generation || !key.equals(g.album)) return;
            if (batch ? !items.equals(g.selection.snapshot())
                    : g.viewer == null || g.viewer.m != items.get(0)) {
                if (encrypted) g.toast(tr(R.string.ui_encrypted_selection_changed_so_server_originals));
                return;
            }
            stopScanForRemoval();
            if (encrypted && g.viewer != null) g.viewer.close();
            var message = fileProgress(tr(R.string.ui_deleting_server_files));
            transfers().execute(() -> deleteFiles(current, dir, key, token, items, message, encrypted, copied));
        };
        String target = items.size() == 1 ? tr(R.string.ui_quoted_name, items.get(0).remote.substring(dir.length())) : tr(R.string.ui_selected_items, items.size());
        String messageText = encrypted
                ? tr(R.string.ui_encrypted_deleting_server_originals_is_permanent, target)
                : copied
                ? tr(R.string.ui_copied_before_delete, target, destination)
                : tr(R.string.ui_these_files_will_bypass_local_trash, target);
        g.dangerPrompt(tr(R.string.ui_delete_server_originals),
                g.label(messageText, 16, false),
                tr(R.string.ui_delete_permanently), () -> {
                    remove.run();
                    return true;
                }, null);
    }

    // 逐个核对路径、大小和修改时间。遇到失败立即停止，只移除已确认删除的项目。
    private void deleteFiles(Server current, String dir, String key, int token, List<Media> items,
                             TextView message, boolean encrypted, boolean afterMove) {
        var removed = new HashSet<Media>();
        String failure = null;
        for (Media item : items) {
            if (Thread.currentThread().isInterrupted()) break;
            try {
                if (encrypted) current.discard(item);
                current.deleteFile(item, dir, afterMove, encrypted);
            } catch (Exception error) {
                failure = RemoteActions.failure(error);
                break;
            }
            item.removed = true;
            item.autoCoverAlbum = null;
            current.discard(item);
            removed.add(item);
            int count = removed.size();
            if (items.size() > 1 && (count == 1 || count == items.size() || count % 5 == 0))
                g.runOnUiThread(() -> {
                    if (fileOperation != null && token == generation)
                        message.setText(tr(R.string.ui_delete_server_progress) + count + " / " + items.size());
                });
        }
        // 先处理已成功的项目，即使用户切换目录或后续文件删除失败也不能漏掉。
        invalidateRemoved(removed, key, dir);
        String result = failure;
        g.runOnUiThread(() -> {
            if (g.isDestroyed() || token != generation) return;
            if (fileOperation != null) fileOperation.dismiss();
            fileOperation = null;
            showRemoved(removed, key);
            if (encrypted) {
                String summary = tr(R.string.ui_encrypted) + items.size() + tr(R.string.ui_items_server_originals_deleted) + removed.size() + tr(R.string.ui_item_unit);
                g.toast(result == null ? summary : summary + "\n" + result);
                return;
            }
            String count = tr(R.string.ui_deleted) + removed.size() + tr(R.string.ui_item_unit);
            g.toast(result == null ? count : removed.isEmpty() ? result : count + "，" + result);
        });
    }

    // 直接移动和删除都使旧路径失效，只处理服务器已确认的项目。
    void invalidateRemoved(Set<Media> removed, String key, String dir) {
        if (!removed.isEmpty()) {
            for (var item : removed) FolderPreview.changed(g, item, null);
            var ids = discardFiles(removed);
            String scope = removed.iterator().next().scope;
            NetworkCover.removeItems(g, key, scope, dir, ids);
        }
    }

    void showRemoved(Set<Media> removed, String key) {
        if (!removed.isEmpty()) {
            var files = new ArrayList<>(g.albums.getOrDefault(key, List.of()));
            files.removeAll(removed);
            if (folders.inside() && !files.isEmpty()) FolderPreview.ensureCover(g, files.get(0));
            g.albums.put(key, files);
            if (g.viewer != null && removed.contains(g.viewer.m)) g.viewer.close();
            g.selection.clear();
            if (key.equals(g.album)) g.render();
        }
    }

    void close() {
        if (g.root != null) g.root.removeCallbacks(revisit);
        display.reset();
        folderPreview.enter();
        readingAlbum = null;
        g.updateReadPriority();
        folders.clear();
        if (fileOperation != null) fileOperation.dismiss();
        fileOperation = null;
        generation++;
        scan = null;
        loadingAlbum = false;
        albumError = null;
        previews.clear();
        coverEntry = null;
        latestEntry = 0;
        if (picker != null) picker.dismiss();
        picker = null;
        hideProgress();
        if (downloads != null) {
            downloads.close();
            downloads = null;
        }
        if (server != null) {
            Server old = server;
            server = null;
            // 离开网络相册后，仍在播放的连接由小窗负责释放。
            if (g.floatingViewer == null || g.floatingViewer.videoServer != old)
                new Thread(old::close).start();
        }
    }
}
