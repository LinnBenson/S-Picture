package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;

import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** 只控制应用内的相册入口，不改变媒体原件和服务器权限。 */
final class AlbumSecurity {
    private static final String LOCKS = "albums";
    private static final String BIO = "biometric";
    private static final int STRONG = BiometricManager.Authenticators.BIOMETRIC_STRONG;
    private final Gallery g;
    private final SharedPreferences prefs;
    private Set<String> keys;
    private android.app.Dialog dialog;
    private CancellationSignal signal;
    private int generation;
    boolean protectedPrompt;

    AlbumSecurity(Gallery gallery) {
        g = gallery;
        prefs = g.getSharedPreferences("album_security", Context.MODE_PRIVATE);
        keys = prefs.getStringSet(LOCKS, Set.of());
    }

    boolean enabled() {
        return AlbumCredential.enabled(prefs);
    }

    Set<String> lockedAlbums() {
        return Set.copyOf(keys);
    }

    boolean locked(String key) {
        return key != null && (VaultStore.TITLE.equals(key) || keys.contains(key) || ("已删除".equals(key) && enabled()));
    }

    void settings() {
        if (!enabled()) {
            setup(g::render);
            return;
        }
        boolean bio = prefs.getBoolean(BIO, false);
        g.choose(tr(R.string.ui_album_security), new String[]{tr(R.string.ui_change_password), bio ? tr(R.string.ui_disable_fingerprint_unlock) : tr(R.string.ui_enable_fingerprint_unlock),
                tr(R.string.ui_turn_off_protection)},
                g.menuIcons(R.drawable.ic_key, R.drawable.ic_fingerprint, R.drawable.ic_unlock), null, 0, 2, i -> verify(() -> {
            if (i == 0) setup(g::render);
            else if (i == 1) {
                if (bio) setBio(false);
                else if (available()) biometric(() -> setBio(true), null);
                else g.toast(tr(R.string.ui_add_a_fingerprint_in_system_settings));
            } else confirmDisable();
        }));
    }

    private void setBio(boolean value) {
        prefs.edit().putBoolean(BIO, value).apply();
        g.render();
    }

    private void confirmDisable() {
        if (g.vault.busy || VaultStore.occupied(g)) {
            g.toast(tr(R.string.ui_restore_encrypted_files_first));
            return;
        }
        dialog = g.dangerPrompt(tr(R.string.ui_disable_security_question), g.label(tr(R.string.ui_locked_albums_and_recently_deleted_will), 16, false),
                tr(R.string.ui_disable_security_action), () -> {
                    VaultBackup.disable(g);
                    prefs.edit().clear().apply();
                    keys = Set.of();
                    g.refreshProtectedAlbums();
                    return true;
                }, null);
    }

    void toggle(String key) {
        if (!enabled()) {
            setup(() -> change(key, true));
        } else if (locked(key)) {
            // 已验证的相册菜单才提供解除操作。
            change(key, false);
        } else change(key, true);
    }

    private void change(String key, boolean lock) {
        if (lock) {
            var edited = new HashSet<>(keys);
            edited.add(key);
            keys = edited;
            prefs.edit().putStringSet(LOCKS, edited).apply();
        } else forget(key);
        g.refreshProtectedAlbums();
    }

    void forget(String key) {
        if (!keys.contains(key)) return;
        var edited = new HashSet<>(keys);
        edited.remove(key);
        keys = edited;
        prefs.edit().putStringSet(LOCKS, edited).apply();
    }

    void access(String key, Runnable action) {
        if (!locked(key)) {
            action.run();
            return;
        }
        Runnable verified = () -> prompt(key, action);
        if (prefs.getBoolean(BIO, false) && available())
            biometric(verified, () -> verify(verified));
        else verify(verified);
    }

    // 从锁定相册的菜单跳转到连接密码弹窗时，仍需在退后台时撤销授权。
    void prompt(String key, Runnable action) {
        boolean previous = protectedPrompt;
        protectedPrompt = locked(key);
        try {
            action.run();
        } finally {
            protectedPrompt = previous;
        }
    }

    private boolean available() {
        return g.getSystemService(BiometricManager.class).canAuthenticate(STRONG)
                == BiometricManager.BIOMETRIC_SUCCESS;
    }

    private void biometric(Runnable success, Runnable fallback) {
        int request = ++generation;
        signal = new CancellationSignal();
        var prompt = new BiometricPrompt.Builder(g).setTitle(tr(R.string.ui_verify_identity))
                .setAllowedAuthenticators(STRONG)
                .setNegativeButton(fallback == null ? tr(R.string.ui_cancel) : tr(R.string.ui_use_password), g.getMainExecutor(),
                        (d, i) -> {
                            if (request == generation && fallback != null) fallback.run();
                        }).build();
        prompt.authenticate(signal, g.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                if (request != generation) return;
                signal = null;
                success.run();
            }

            @Override
            public void onAuthenticationError(int code, CharSequence error) {
                if (request != generation || code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                        || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED) return;
                if (fallback != null) fallback.run();
                else g.toast(error.toString());
            }
        });
    }

    private void setup(Runnable done) {
        password(true, done);
    }

    private void verify(Runnable done) {
        password(false, done);
    }

    private void password(boolean setup, Runnable done) {
        int request = ++generation;
        var panel = new AlbumPasswordDialog(g, setup, enabled());
        dialog = panel;
        var first = panel.first;
        var repeat = panel.repeat;
        panel.open(() -> {
            var text = first.getText();
            int count = Character.codePointCount(text, 0, text.length());
            if (count < 4 || count > 20) {
                panel.problem(first, tr(R.string.ui_enter_4_20_characters));
                return;
            }
            if (setup && !android.text.TextUtils.equals(first.getText(), repeat.getText())) {
                panel.problem(repeat, tr(R.string.ui_passwords_do_not_match));
                return;
            }
            var buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(text));
            byte[] password = new byte[buffer.remaining()];
            buffer.get(password);
            if (buffer.hasArray()) Arrays.fill(buffer.array(), (byte) 0);
            first.setText("");
            if (setup) repeat.setText("");
            panel.busy(true);
            g.io.execute(() -> {
                var result = check(setup, password);
                g.runOnUiThread(() -> {
                    if (generation != request || !panel.isShowing()) return;
                    if (result.error == null) {
                        if (setup) AlbumCredential.save(prefs, result.value);
                        panel.dismiss();
                        dialog = null;
                        done.run();
                    } else {
                        panel.busy(false);
                        panel.problem(first, result.error);
                    }
                });
            });
        });
    }

    private record Result(String value, String error) {}

    private Result check(boolean setup, byte[] password) {
        try {
            if (setup) return new Result(AlbumCredential.create(password), null);
            return new Result(null, AlbumCredential.verify(g, prefs, password));
        } catch (Exception e) {
            return new Result(null, tr(R.string.ui_security_key_unavailable_try_again_later));
        } finally {
            Arrays.fill(password, (byte) 0);
        }
    }

    void backupDialog(AlbumPasswordDialog panel) {
        dialog = panel;
        panel.setOnDismissListener(d -> {
            if (dialog == panel) dialog = null;
        });
    }

    void stop() {
        generation++;
        if (signal != null) signal.cancel();
        signal = null;
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }
}
