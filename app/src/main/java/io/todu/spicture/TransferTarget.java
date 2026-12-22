package io.todu.spicture;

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
        g.net.keys.prompt(album.key(), album.label(g), "连接", this::browse);
    }

    private void browse(NetworkLogin entered) {
        String initial;
        try {
            initial = new org.json.JSONArray(album.data()).getString(3);
            root = browseServer ? "/" : initial;
        } catch (org.json.JSONException invalid) {
            g.toast("相册目录无效");
            return;
        }
        server = new Server(album.endpoints(), album.literal());
        g.net.uploadServer = server;
        g.security.prompt(album.key(), () -> {
            if (g instanceof ShareReceiver) {
                // 分享直接写入已选相册，不枚举服务器目录。
                connecting = g.sheet();
                connecting.setOnCancelListener(d -> cancel());
                connecting.present(g.sheetBody(connecting, "正在连接"), false);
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
                synchronized (server) {
                    if (cancelled || g.isDestroyed()) return;
                    server.connect(g, album.ssh(), album.user(), secret);
                }
                if (connecting == null) read(root, browseServer && !initial.equals("/") ? initial : null);
                else g.runOnUiThread(() -> {
                    if (active()) select(root);
                });
            } catch (Exception error) {
                fail("目标相册连接失败");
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
        picker.loading("正在读取目录");
        g.io.execute(() -> read(path, null));
    }

    // 只请求用户打开的这一层，不为选择目标递归扫描整个相册。
    private void read(String path, String fallback) {
        try {
            if (cancelled) return;
            List<Server.Entry> folders = server.list(path).stream()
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
            else fail("无法读取目标目录");
        }
    }

    private void createFolder(String parent) {
        if (loading || !active() || !parent.startsWith(root)) return;
        var input = new android.widget.EditText(g);
        input.setSingleLine();
        input.setHint("文件夹名称");
        g.security.prompt(album.key(), () -> g.prompt("新建文件夹", input, "创建", () -> {
            String name = input.getText().toString().trim();
            if (!server.validFolderName(name)) {
                input.setError("文件夹名称无效");
                return false;
            }
            if (loading || !active()) return true;
            loading = true;
            picker.loading("正在创建文件夹");
            g.io.execute(() -> {
                if (cancelled) return;
                try {
                    server.createFolder(parent, name);
                    read(parent + name + "/", null);
                } catch (Exception failure) {
                    fail("创建失败，请检查重名和写入权限");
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
