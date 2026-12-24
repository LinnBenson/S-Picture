package io.todu.spicture;

import android.content.SharedPreferences;
import android.util.Base64;

import com.jcraft.jsch.JSch;
import java.util.Arrays;

/** 认证方式不参与目录和保险箱来源标识，切换认证不改变原相册的身份。 */
final class NetworkLogin {
    final String password;
    final SftpIdentity identity;
    final boolean remember;

    NetworkLogin(String password) {
        this(password, null, true);
    }

    NetworkLogin(String password, SftpIdentity identity, boolean remember) {
        this.password = password;
        this.identity = identity;
        this.remember = remember;
    }

    private static String mode(String key) { return "loginMode:" + key; }

    static boolean usesKey(Gallery g, String key) {
        return g.prefs.getString(mode(key), "").startsWith("key");
    }

    static boolean remember(Gallery g, String key) {
        return !g.prefs.getString(mode(key), "").endsWith("Once");
    }

    // 私钥与口令分别加密并绑定不同用途，使用同一个偏好项保证清除时不会残留其中一项。
    String seal(String key, String data) throws Exception {
        if (!remember) return null;
        if (identity == null) return AlbumPasswords.seal(key, data, password);
        byte[] bytes = identity.copy();
        try {
            return AlbumPasswords.seal("private:" + key, data, Base64.encodeToString(bytes, Base64.NO_WRAP))
                    + ":" + AlbumPasswords.seal("phrase:" + key, data, password);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    void validate() throws Exception {
        if (identity == null) return;
        JSch client = new JSch();
        try {
            identity.install(client, password);
        } finally {
            client.removeAllIdentity();
        }
    }

    void store(SharedPreferences.Editor edit, String key, String sealed) {
        if (identity == null && remember) edit.remove(mode(key));
        else edit.putString(mode(key), identity == null ? "passwordOnce" : remember ? "key" : "keyOnce");
        edit.putString(AlbumPasswords.slot(key), sealed);
    }

    // 扫码导入密钥认证的相册后，由接收方在本机选择私钥。
    static void requireKey(SharedPreferences.Editor edit, String key) {
        edit.putString(mode(key), "key");
    }

    static void forget(SharedPreferences.Editor edit, String key) {
        edit.remove(mode(key)).remove(AlbumPasswords.slot(key));
    }

    static NetworkLogin read(Gallery g, String key, String data) {
        return read(g.prefs, key, data);
    }

    static NetworkLogin read(SharedPreferences prefs, String key, String data) {
        String sealed = prefs.getString(AlbumPasswords.slot(key), null);
        if (sealed == null) return null;
        try {
            if (!prefs.getString(mode(key), "").startsWith("key")) return new NetworkLogin(AlbumPasswords.open(key, data, sealed));
            int split = sealed.indexOf(':');
            if (split < 0) return null;
            String pass = AlbumPasswords.open("phrase:" + key, data, sealed.substring(split + 1));
            byte[] bytes = Base64.decode(AlbumPasswords.open("private:" + key, data,
                    sealed.substring(0, split)), Base64.NO_WRAP);
            return new NetworkLogin(pass, SftpIdentity.parse(bytes), true);
        } catch (Exception unavailable) {
            return null;
        }
    }
}
