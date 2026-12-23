package io.todu.spicture;

import java.io.IOException;
import java.util.*;
import javax.crypto.AEADBadTagException;

/** 先核对目标和本机身份，再选择创建或解锁。网络等待期间不保留密码。 */
final class VaultSetup {
    private final Gallery g;
    private final String target, session, data;

    VaultSetup(Gallery g) {
        this.g = g;
        target = g.prefs.getString(Backup.TARGET, "");
        session = g.prefs.getString(Backup.SESSION, "");
        data = g.prefs.getString(target, "");
    }

    void start() {
        if (!VaultBackup.secure(g)) g.toast("请先设置系统锁屏密码");
        else if (!g.security.enabled()) g.toast("请先在隐私与权限中设置相册锁");
        else if (Backup.allowManual(g)) g.security.access(VaultStore.TITLE, this::inspect);
    }

    private boolean current() {
        return !g.isDestroyed() && g.foreground() && !VaultBackup.enabled(g.prefs)
                && target.equals(g.prefs.getString(Backup.TARGET, null))
                && data.equals(g.prefs.getString(target, null))
                && session.equals(g.prefs.getString(Backup.SESSION, null)) && VaultBackup.allowed(g);
    }

    private void inspect() {
        var progress = g.sheet();
        var body = g.sheetBody(progress, "正在检查加密备份");
        body.addView(new android.widget.ProgressBar(g), -1, g.dp(42));
        var request = new BackupRun(g::isDestroyed);
        progress.setOnCancelListener(d -> request.cancel());
        progress.present(body, true);
        g.io.execute(() -> {
            try (var connection = new BackupTarget(g, target, request)) {
                byte[] config = connection.vaultConfig(new TransferRead(
                        request, 1, new NetworkConcurrency.Transfer(g.prefs)));
                g.runOnUiThread(() -> {
                    if (!progress.isShowing()) return;
                    progress.dismiss();
                    if (current()) prompt(config);
                });
            } catch (Exception unavailable) {
                g.runOnUiThread(() -> {
                    if (!progress.isShowing()) return;
                    progress.dismiss();
                    g.toast("无法读取加密备份，请检查连接和备份目录");
                });
            }
        });
    }

    private void prompt(byte[] config) {
        boolean create = config == null;
        var panel = new AlbumPasswordDialog(g, create, create ? "设置备份密码" : "输入备份密码",
                "6–20 位密码", (create ? "忘记密码将无法在其他设备还原。\n" : "")
                + "删除或移出加密相册会同步删除其他设备的加密副本。");
        g.security.backupDialog(panel);
        panel.open(() -> {
            var text = panel.first.getText();
            int length = Character.codePointCount(text, 0, text.length());
            if (length < 6 || length > 20) {
                panel.problem(panel.first, "请输入 6–20 位密码");
                return;
            }
            if (create && !android.text.TextUtils.equals(text, panel.repeat.getText())) {
                panel.problem(panel.repeat, "两次输入的密码不一致");
                return;
            }
            if (!current() || !Backup.allowManual(g)) return;
            char[] password = new char[text.length()];
            text.getChars(0, text.length(), password, 0);
            panel.first.setText("");
            if (create) panel.repeat.setText("");
            panel.busy(true);
            g.io.execute(() -> enable(panel, password, config));
        });
    }

    private void enable(AlbumPasswordDialog panel, char[] password, byte[] config) {
        try {
            var keys = VaultKeys.unlock(password, config);
            Arrays.fill(password, '\0');
            String wrapped = keys.seal(session);
            if (config == null) {
                try (var connection = new BackupTarget(g, target)) {
                    if (!data.equals(connection.data) || !Backup.manualNetwork(g)) throw new IOException();
                    connection.vault().create(keys.config, () -> g.isDestroyed()
                            || !session.equals(g.prefs.getString(Backup.SESSION, null)));
                }
            }
            g.runOnUiThread(() -> {
                if (!panel.isShowing()) return;
                panel.dismiss();
                if (!current()) return;
                g.prefs.edit().putString(VaultBackup.KEY, wrapped).putString(VaultBackup.ID, keys.id)
                        .putString(VaultBackup.DIRTY, UUID.randomUUID().toString())
                        .remove(VaultBackup.STATUS).apply();
                BackupJob.configure(g);
                g.toast("已开启加密相册备份");
            });
        } catch (Exception error) {
            g.runOnUiThread(() -> {
                if (!panel.isShowing()) return;
                panel.busy(false);
                panel.problem(panel.first, error instanceof AEADBadTagException
                        ? "密码错误或备份配置损坏" : "无法开启，请检查备份位置后重试");
            });
        } finally {
            Arrays.fill(password, '\0');
        }
    }
}
