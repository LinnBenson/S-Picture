package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;

/** 校验值绑定本机密钥，单独复制偏好文件无法离线枚举密码。仅在后台线程调用。 */
final class AlbumCredential {
    private static final String ALIAS = "spicture.album.pin.v1";
    private static final String VALUE = "verifier";
    private static final String FAILURES = "failures";
    private static final String UNTIL = "until";

    static boolean enabled(SharedPreferences prefs) {
        return prefs.contains(VALUE);
    }

    private static SecretKey key(boolean create) throws Exception {
        var store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        var existing = (SecretKey) store.getKey(ALIAS, null);
        if (existing != null || !create) return existing;
        var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256,
                "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).build());
        return generator.generateKey();
    }

    private static byte[] sign(byte[] salt, byte[] password, boolean create) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(key(create));
        mac.update(salt);
        return mac.doFinal(password);
    }

    static String create(byte[] password) throws Exception {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return Base64.encodeToString(salt, Base64.NO_WRAP) + "."
                + Base64.encodeToString(sign(salt, password, true), Base64.NO_WRAP);
    }

    static void save(SharedPreferences prefs, String value) {
        prefs.edit().putString(VALUE, value).remove("complex")
                .remove(FAILURES).remove(UNTIL).remove("boot").remove("elapsedUntil").apply();
    }

    // 五次错误后逐步延长等待时间。重新进入密码面板不会重置失败次数。
    static synchronized String verify(Gallery g, SharedPreferences prefs, byte[] password) throws Exception {
        long now = System.currentTimeMillis();
        long elapsed = android.os.SystemClock.elapsedRealtime();
        int boot = android.provider.Settings.Global.getInt(g.getContentResolver(),
                android.provider.Settings.Global.BOOT_COUNT, -1);
        // 同一次启动只按单调时钟计时，重启后再按持久化的截止时间恢复。
        long wait = boot >= 0 && prefs.getInt("boot", -1) == boot
                ? prefs.getLong("elapsedUntil", 0) - elapsed : prefs.getLong(UNTIL, 0) - now;
        if (wait > 0 && wait <= 960000) return tr(R.string.ui_try_again_in) + ((wait + 999) / 1000) + tr(R.string.ui_seconds);
        String[] parts = prefs.getString(VALUE, "").split("[.]");
        byte[] salt = Base64.decode(parts[0], Base64.NO_WRAP);
        byte[] expected = Base64.decode(parts[1], Base64.NO_WRAP);
        if (MessageDigest.isEqual(expected, sign(salt, password, false))) {
            prefs.edit().remove(FAILURES).remove(UNTIL).remove("boot").remove("elapsedUntil").apply();
            return null;
        }
        int count = prefs.getInt(FAILURES, 0) + 1;
        var edit = prefs.edit().putInt(FAILURES, count);
        int seconds = count < 5 ? 0 : 30 << Math.min(count - 5, 5);
        if (seconds > 0) edit.putLong(UNTIL, now + seconds * 1000L)
                .putInt("boot", boot).putLong("elapsedUntil", elapsed + seconds * 1000L);
        edit.apply();
        return seconds == 0 ? tr(R.string.ui_incorrect_password) : tr(R.string.ui_try_again_in) + seconds + tr(R.string.ui_seconds);
    }
}
