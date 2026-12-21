package io.todu.spicture;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;

import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** 相册配置只存连接信息。密码单独加密，并绑定相册名与完整配置，防止跨服务器复用。 */
final class AlbumPasswords {
    private static final String ALIAS = "spicture.network.v1";
    private static final String PROVIDER = "AndroidKeyStore";

    static String slot(String album) {
        return "credential:" + ThumbnailStore.hash(album);
    }

    private static synchronized SecretKey key(String alias, boolean create) throws GeneralSecurityException, IOException {
        var store = KeyStore.getInstance(PROVIDER);
        store.load(null);
        var key = (SecretKey) store.getKey(alias, null);
        if (key != null) return key;
        if (!create) throw new KeyStoreException();
        var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        generator.init(
                new KeyGenParameterSpec.Builder(
                                alias,
                                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build());
        return generator.generateKey();
    }

    static String seal(String album, String config, String password)
            throws GeneralSecurityException, IOException {
        return sealWith(ALIAS, album, config, password);
    }

    // 加密相册和连接凭据使用不同的密钥库条目，共用相同的认证加密格式。
    static String sealWith(String alias, String album, String config, String password)
            throws GeneralSecurityException, IOException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(alias, true));
        cipher.updateAAD(binding(album, config));
        return Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)
                + "."
                + Base64.encodeToString(
                        cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
    }

    static String open(String album, String config, String encoded)
            throws GeneralSecurityException, IOException {
        return openWith(ALIAS, album, config, encoded);
    }

    static String openWith(String alias, String album, String config, String encoded)
            throws GeneralSecurityException, IOException {
        int dot = encoded.indexOf('.');
        if (dot <= 0) throw new GeneralSecurityException();
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.DECRYPT_MODE,
                key(alias, false),
                new GCMParameterSpec(
                        128, Base64.decode(encoded.substring(0, dot), Base64.NO_WRAP)));
        cipher.updateAAD(binding(album, config));
        return new String(
                cipher.doFinal(Base64.decode(encoded.substring(dot + 1), Base64.NO_WRAP)),
                StandardCharsets.UTF_8);
    }

    private static byte[] binding(String album, String config) {
        return (album + "\u0000" + config).getBytes(StandardCharsets.UTF_8);
    }
}
