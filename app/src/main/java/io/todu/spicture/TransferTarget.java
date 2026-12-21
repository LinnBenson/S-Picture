package io.todu.spicture;


import java.util.List;
import java.util.function.BiConsumer;

/** 独立持有目标连接。选择目录后把连接交给传输任务，源相册的浏览会话保持不变。 */
final class TransferTarget {
    private final Gallery g;
    private final SavedConnection album;
    private final BiConsumer<Server, String> selected;
    private DirectoryPicker picker;
    private Server server;
    private String root;
    private boolean loading;
    private volatile boolean cancelled;

    TransferTarget(Gallery g, SavedConnection album, BiConsumer<Server, String> selected) {
        this.g = g;
        this.album = album;
        this.selected = selected;
    }

    void open() {
        if (g.prefs.contains(AlbumPasswords.slot(album.key()))) browse(null);
        else promptLogin();
    }

    private void promptLogin() {
        g.net.keys.prompt(album.key(), album.label(g), "连接", this::browse);
    }

    private void browse(NetworkLogin entered) {
        try {
            root = new org.json.JSONArray(album.data()).getString(3);
        } catch (org.json.JSONException invalid) {
            g.toast("相册目录无效");
            return;
        }
        server = new Server(album.endpoint(), album.literal());
        g.net.uploadServer = server;
        g.security.prompt(album.key(), () -> picker = new DirectoryPicker(g,
                album.ssh() || album.endpoint().base() != null, root, this::load, path -> {
                    if (loading || cancelled || !picker.visible()) return;
                    picker.dismiss();
                    g.security.prompt(album.key(), () -> selected.accept(server, path));
                }, this::cancel));
        loading = true;
        g.io.execute(() -> {
            NetworkLogin secret = entered == null ? album.login(g) : entered;
            if (secret == null) {
                g.runOnUiThread(() -> {
                    if (!active()) return;
                    picker.dismiss();
                    cancel();
                    g.security.prompt(album.key(), () -> new TransferTarget(g, album, selected).promptLogin());
                });
                return;
            }
            try {
                // 连接建立期间取消时，等登录结束再释放，避免遗留刚创建的会话。
                synchronized (server) {
                    if (cancelled || g.isDestroyed()) return;
                    server.connect(g, album.ssh(), album.user(), secret);
                }
                read(root);
            } catch (Exception error) {
                fail("目标相册连接失败");
            }
        });
    }

    private boolean active() {
        return !cancelled && !g.isDestroyed() && picker.visible();
    }

    private void load(String path) {
        if (loading || !active() || !path.startsWith(root)) return;
        loading = true;
        picker.loading("正在读取目录");
        g.io.execute(() -> read(path));
    }

    // 只请求用户打开的这一层，不为选择目标递归扫描整个相册。
    private void read(String path) {
        try {
            if (cancelled) return;
            List<Server.Entry> folders = server.list(path).stream()
                    .filter(Server.Entry::directory)
                    .filter(e -> server.canDescend(e.name()))
                    .collect(java.util.stream.Collectors.toList());
            g.runOnUiThread(() -> {
                if (!active()) return;
                loading = false;
                picker.show(path, folders);
            });
        } catch (Exception error) {
            fail("无法读取目标目录");
        }
    }

    private void fail(String message) {
        g.runOnUiThread(() -> {
            if (!active()) return;
            loading = false;
            if (!picker.restore()) {
                picker.dismiss();
                cancel();
            }
            g.toast(message);
        });
    }

    private void cancel() {
        cancelled = true;
        if (g.net.uploadServer == server) g.net.uploadServer = null;
        g.io.execute(() -> {
            synchronized (server) {
                server.close();
            }
        });
    }
}
