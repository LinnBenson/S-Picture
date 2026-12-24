package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import java.io.IOException;
import java.util.List;

/** 验证只发生在相册入口。页面留在后台时保留会话，返回相册列表时撤销所有读取权限。 */
final class Vault {
    private final Gallery g;
    static final int LOCATION = 77;
    private List<Media> pending;
    private int request;
    boolean busy;
    private boolean outdated;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener updates =
            (prefs, key) -> {
                if (VaultBackup.REVISION.equals(key)) {
                    outdated = true;
                    refreshPending();
                }
            };

    // 同步只通知已打开的加密相册，不打断正在播放的内容或多选操作。
    void refreshPending() {
        if (outdated && open() && g.viewer == null && !g.selection.active && !busy) refresh();
    }

    Vault(Gallery g) { this.g = g; }

    boolean open() { return VaultStore.TITLE.equals(g.album); }

    void enter() {
        if (!g.security.enabled() || open()) return;
        g.album = VaultStore.TITLE;
        g.prefs.registerOnSharedPreferenceChangeListener(updates);
        g.renderFolder(null);
        refresh();
    }

    void refresh() {
        outdated = false;
        int token = ++request;
        g.io.execute(() -> {
            try {
                var result = VaultStore.list(g);
                g.runOnUiThread(() -> {
                    if (token != request || !open() || g.isDestroyed()) return;
                    VaultProvider.unlock(result.items());
                    g.albums.put(VaultStore.TITLE, result.items());
                    g.render();
                    if (result.errors() > 0) g.toast(result.errors() + tr(R.string.ui_could_not_be_decrypted_encrypted_copies));
                });
            } catch (IOException failure) {
                g.runOnUiThread(() -> {
                    if (token == request && open() && !g.isDestroyed()) g.toast(tr(R.string.ui_cannot_read_encrypted_album));
                });
            }
        });
    }

    void leave() {
        g.prefs.unregisterOnSharedPreferenceChangeListener(updates);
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

    void delete(List<Media> items) {
        if (!open() || busy || items.isEmpty()) return;
        var selected = List.copyOf(items);
        String note = VaultBackup.enabled(g.prefs) ? tr(R.string.ui_encrypted_copies_on_the_server_and) : tr(R.string.ui_this_cannot_be_undone);
        g.prompt(tr(R.string.ui_delete_vault_prefix) + selected.size() + tr(R.string.ui_item_question), g.label(note, 16, false), tr(R.string.ui_delete), () -> {
            if (open() && !busy && g.security.enabled()) {
                busy = true;
                g.io.execute(() -> erase(selected));
            }
            return true;
        }, null);
    }

    private void erase(List<Media> selected) {
        int count = 0;
        for (Media item : selected) {
            if (item.vault == null) continue;
            try {
                VaultBackup.remove(g, item.vault);
                count++;
            } catch (IOException failure) {
                // 已同步移除的原件不再重复登记。
            }
        }
        VaultBackup.changed(g);
        int removed = count;
        g.runOnUiThread(() -> {
            busy = false;
            if (g.isDestroyed() || !open()) return;
            if (g.viewer != null) g.viewer.close();
            g.selection.clear();
            refresh();
            if (removed < selected.size()) g.toast(tr(R.string.ui_some_files_could_not_be_deleted));
        });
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
        String detail = tr(R.string.ui_if_the_original_folder_is_unavailable) + VaultStore.FALLBACK;
        g.prompt(tr(R.string.ui_decrypt_question), g.label(detail, 16, false), tr(R.string.ui_restore_action), () -> {
            if (!busy && open() && g.security.enabled())
                new VaultTransfer(g, List.copyOf(items), true).start();
            return true;
        }, null);
    }
}
