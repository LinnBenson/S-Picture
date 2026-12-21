package io.todu.spicture;

import java.io.IOException;
import java.util.List;

/** 验证只发生在相册入口。页面留在后台时保留会话，返回相册列表时撤销所有读取权限。 */
final class Vault {
    private final Gallery g;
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

    void transfer(List<Media> items) {
        if (items.isEmpty() || busy || !g.security.enabled()) return;
        boolean restore = open();
        boolean remote = items.get(0).remote != null;
        String detail = restore
                ? "优先还原到原目录。原目录不可用时，将保存到本机 " + VaultStore.FALLBACK
                : remote ? "全部加密并校验成功后，将自动永久删除服务器上的 " + items.size()
                        + " 个原件。卸载应用或清除应用数据会丢失加密相册。"
                : "加密后会请求删除原件。若保留原件，其他应用仍能访问它。卸载应用或清除应用数据会丢失加密相册。";
        g.prompt(restore ? "解除加密并还原" : "添加到加密相册",
                g.label(detail, 16, false), restore ? "还原" : remote ? "加密并删除原件" : "加密", () -> {
                    if (!busy && open() == restore && g.security.enabled())
                        new VaultTransfer(g, List.copyOf(items), restore).start();
                    return true;
                }, null);
    }
}
