package io.todu.spicture;

import java.io.IOException;
import java.util.List;

/** 验证只发生在相册入口。页面留在后台时保留会话，返回相册列表时撤销所有读取权限。 */
final class Vault {
    private final Gallery g;
    static final int LOCATION = 77;
    private List<Media> pending;
    private int request;
    boolean busy;

    Vault(Gallery g) { this.g = g; }

    boolean open() { return VaultStore.TITLE.equals(g.album); }

    void enter() {
        if (!g.security.enabled() || open()) return;
        g.album = VaultStore.TITLE;
        g.renderFolder(null);
        refresh();
    }

    void refresh() {
        int token = ++request;
        g.io.execute(() -> {
            try {
                var result = VaultStore.list(g);
                g.runOnUiThread(() -> {
                    if (token != request || !open() || g.isDestroyed()) return;
                    VaultProvider.unlock(result.items());
                    g.albums.put(VaultStore.TITLE, result.items());
                    g.render();
                    if (result.errors() > 0) g.toast(result.errors() + " 项无法解密，已保留密文");
                });
            } catch (IOException failure) {
                g.runOnUiThread(() -> {
                    if (token == request && open() && !g.isDestroyed()) g.toast("无法读取加密相册");
                });
            }
        });
    }

    void leave() {
        request++;
        VaultProvider.lock();
        g.albums.remove(VaultStore.TITLE);
        g.recent.clear();
    }

    // 权限弹窗期间若已退出浏览或更改选择，不再使用旧的导入请求。
    void locationResult() {
        var items = pending;
        pending = null;
        if (items == null || busy || open() || !g.security.enabled()) return;
        if (g.selection.active ? !items.equals(g.selection.snapshot())
                : g.viewer == null || g.viewer.m != items.get(0)) return;
        // 即使拒绝，也只尝试打开未脱敏的原件。系统仍允许读取应用自己的文件。
        new VaultTransfer(g, items, false).start();
    }

    void transfer(List<Media> items) {
        if (items.isEmpty() || busy || pending != null || !g.security.enabled()) return;
        if (!open()) {
            if (items.get(0).remote == null && !MediaManagement.originalAllowed(g)) {
                pending = List.copyOf(items);
                g.requestPermissions(new String[]{android.Manifest.permission.ACCESS_MEDIA_LOCATION}, LOCATION);
                return;
            }
            new VaultTransfer(g, List.copyOf(items), false).start();
            return;
        }
        String detail = "若无法还原到原目录，将保存到本机 " + VaultStore.FALLBACK;
        g.prompt("解除加密并还原", g.label(detail, 16, false), "还原", () -> {
            if (!busy && open() && g.security.enabled())
                new VaultTransfer(g, List.copyOf(items), true).start();
            return true;
        }, null);
    }
}
