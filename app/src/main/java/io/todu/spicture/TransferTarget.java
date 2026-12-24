package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.util.List;
import java.util.function.BiConsumer;

/** 独立持有目标连接。选择目录后把连接交给传输任务，源相册的浏览会话保持不变。 */
final class TransferTarget {
    private final Gallery g;
    private final SavedConnection album;
    private final BiConsumer<Server, String> selected;
    private DirectoryPicker picker;
    private AppSheet connecting;
    private Server server;
    private final boolean browseServer;
    private String root;
    private boolean loading;
    private volatile boolean cancelled;

    TransferTarget(Gallery g, SavedConnection album, boolean browseServer,
            BiConsumer<Server, String> selected) {
        this.g = g;
        this.album = album;
        this.selected = selected;
        this.browseServer = browseServer;
    }

    void open() {
        if (g.prefs.contains(AlbumPasswords.slot(album.key()))) browse(null);
        else promptLogin();
    }

    private void promptLogin() {
        g.net.keys.prompt(album.key(), album.label(g), tr(R.string.ui_connect), this::browse);
    }

    private void browse(NetworkLogin entered) {
        String initial;
        try {
            initial = new org.json.JSONArray(album.data()).getString(3);
            root = browseServer ? "/" : initial;
        } catch (org.json.JSONException invalid) {
            g.toast(tr(R.string.ui_invalid_album_folder));
            return;
        }
        server = new Server(album.endpoints(), album.literal(), album.key());
        g.net.uploadServer = server;
        g.security.prompt(album.key(), () -> {
            if (g instanceof ShareReceiver) {
                // 分享直接写入已选相册，不枚举服务器目录。
                connecting = g.sheet();
                connecting.setOnCancelListener(d -> cancel());
                connecting.present(g.sheetBody(connecting, tr(R.string.ui_connecting_status)), false);
            } else {
                picker = new DirectoryPicker(g, album.ssh() || album.endpoint().base() != null,
                        root, this::load, path -> {
                            if (!loading && active()) select(path);
                        }, this::cancel);
                picker.allowCreation(this::createFolder);
            }
        });
        loading = true;
        g.io.execute(() -> {
            NetworkLogin secret = entered == null ? album.login(g) : entered;
            if (secret == null) {
                g.runOnUiThread(() -> {
                    if (!active()) return;
                    dismissTarget();
                    cancel();
                    g.security.prompt(album.key(), () -> new TransferTarget(g, album, browseServer, selected).promptLogin());
                });
                return;
            }
            try {
                // 连接建立期间取消时，等登录结束再释放，避免遗留刚创建的会话。
                List<Server.Entry> first = null;
                synchronized (server) {
                    if (cancelled || g.isDestroyed()) return;
                    if (connecting != null || browseServer && !initial.equals("/"))
                        server.connect(g, album.ssh(), album.user(), secret, initial);
                    else first = server.openAlbum(g, album.ssh(), album.user(), secret, root);
                }
                if (connecting == null) read(root, browseServer && !initial.equals("/") ? initial : null, first);
                else g.runOnUiThread(() -> {
                    if (active()) select(root);
                });
            } catch (Exception error) {
                fail(tr(R.string.ui_cannot_connect_to_destination_album));
            }
        });
    }

    private void select(String path) {
        dismissTarget();
        g.security.prompt(album.key(), () -> selected.accept(server, path));
    }

    private void dismissTarget() {
        if (connecting != null) connecting.dismiss();
        else picker.dismiss();
    }

    private boolean active() {
        return !cancelled && !g.isDestroyed() && !g.isFinishing()
                && (connecting != null ? connecting.isShowing() : picker.visible());
    }

    private void load(String path) {
        if (loading || !active() || !path.startsWith(root)) return;
        loading = true;
        picker.loading(tr(R.string.ui_reading_folder));
        g.io.execute(() -> read(path, null));
    }

    // 只请求用户打开的这一层，不为选择目标递归扫描整个相册。
    private void read(String path, String fallback) {
        read(path, fallback, null);
    }

    private void read(String path, String fallback, List<Server.Entry> first) {
        try {
            if (cancelled) return;
            List<Server.Entry> folders = (first == null ? server.list(path) : first).stream()
                    .filter(Server.Entry::directory)
                    .filter(e -> server.canDescend(e.name()))
                    .collect(java.util.stream.Collectors.toList());
            if (fallback != null && folders.isEmpty() && !album.ssh() && album.endpoint().base() == null) {
                read(fallback, null);
                return;
            }
            g.runOnUiThread(() -> {
                if (!active()) return;
                loading = false;
                picker.show(path, folders);
            });
        } catch (Exception error) {
            // 部分共享禁止枚举服务器根目录，仍可从已授权的目录向上浏览。
            if (fallback != null) read(fallback, null);
            else fail(tr(R.string.ui_cannot_read_destination_folder));
        }
    }

    private void createFolder(String parent) {
        if (loading || !active() || !parent.startsWith(root)) return;
        var input = new android.widget.EditText(g);
        input.setSingleLine();
        input.setHint(tr(R.string.ui_folder_name));
        g.security.prompt(album.key(), () -> g.prompt(tr(R.string.ui_new_folder), input, tr(R.string.ui_create), () -> {
            String name = input.getText().toString().trim();
            if (!server.validFolderName(name)) {
                input.setError(tr(R.string.ui_invalid_new_folder));
                return false;
            }
            if (loading || !active()) return true;
            loading = true;
            picker.loading(tr(R.string.ui_creating_folder));
            g.io.execute(() -> {
                if (cancelled) return;
                try {
                    server.createFolder(parent, name);
                    read(parent + name + "/", null);
                } catch (Exception failure) {
                    fail(tr(R.string.ui_cannot_create_folder_check_name_and));
                }
            });
            return true;
        }, null));
    }

    private void fail(String message) {
        g.runOnUiThread(() -> {
            if (!active()) return;
            loading = false;
            if (connecting != null || !picker.restore()) {
                dismissTarget();
                cancel();
            }
            g.toast(message);
        });
    }

    private void cancel() {
        cancelled = true;
        server.abortTransfer();
        if (g.net.uploadServer == server) g.net.uploadServer = null;
        g.io.execute(() -> {
            synchronized (server) {
                server.close();
            }
        });
    }
}
