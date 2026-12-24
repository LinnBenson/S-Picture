package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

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
        if (!VaultBackup.secure(g)) g.toast(tr(R.string.ui_set_a_screen_lock_first));
        else if (!g.security.enabled()) g.toast(tr(R.string.ui_set_an_album_lock_under_privacy));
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
        var body = g.sheetBody(progress, tr(R.string.ui_checking_encrypted_backup));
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
                    g.toast(tr(R.string.ui_cannot_read_encrypted_backup_check_the));
                });
            }
        });
    }

    private void prompt(byte[] config) {
        boolean create = config == null;
        var panel = new AlbumPasswordDialog(g, create, create ? tr(R.string.ui_set_backup_password) : tr(R.string.ui_enter_backup_password),
                tr(R.string.ui_option_6_20_characters), (create ? tr(R.string.ui_without_this_password_you_cannot_restore) : "")
                + tr(R.string.ui_deleting_or_moving_files_out_of));
        g.security.backupDialog(panel);
        panel.open(() -> {
            var text = panel.first.getText();
            int length = Character.codePointCount(text, 0, text.length());
            if (length < 6 || length > 20) {
                panel.problem(panel.first, tr(R.string.ui_enter_6_20_characters));
                return;
            }
            if (create && !android.text.TextUtils.equals(text, panel.repeat.getText())) {
                panel.problem(panel.repeat, tr(R.string.ui_passwords_do_not_match));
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
                g.toast(tr(R.string.ui_encrypted_backup_enabled));
            });
        } catch (Exception error) {
            g.runOnUiThread(() -> {
                if (!panel.isShowing()) return;
                panel.busy(false);
                panel.problem(panel.first, error instanceof AEADBadTagException
                        ? tr(R.string.ui_incorrect_password_or_damaged_backup_settings) : tr(R.string.ui_cannot_enable_backup_check_the_destination));
            });
        } finally {
            Arrays.fill(password, '\0');
        }
    }
}
