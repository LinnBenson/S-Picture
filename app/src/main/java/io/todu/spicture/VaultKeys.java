package io.todu.spicture;

import android.util.Base64;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;

/** 密码只在创建和解锁时使用。后台任务从本机密钥库解封随机主密钥。 */
final class VaultKeys {
    private static final String ALIAS = "spicture.vault.backup.v1";
    private static final String FORMAT = "S Picture vault 1";
    private static final int MAGIC = 0x53505601;
    static final int CONFIG_SIZE = 80;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec master;
    final byte[] config;
    final String id;

    private VaultKeys(byte[] config, byte[] key) throws GeneralSecurityException {
        if (config.length != CONFIG_SIZE || key.length != 32) throw new GeneralSecurityException();
        this.config = config;
        master = new SecretKeySpec(key, "AES");
        Arrays.fill(key, (byte) 0);
        id = encode(MessageDigest.getInstance("SHA-256").digest(config));
    }

    private static String encode(byte[] value) {
        return Base64.encodeToString(value, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static byte[] random(int size) {
        byte[] value = new byte[size];
        RANDOM.nextBytes(value);
        return value;
    }

    static VaultKeys unlock(char[] password, byte[] existing) throws GeneralSecurityException {
        byte[] salt = new byte[16];
        if (existing == null) RANDOM.nextBytes(salt);
        else {
            var input = ByteBuffer.wrap(existing);
            if (existing.length != CONFIG_SIZE || input.getInt() != MAGIC) throw new GeneralSecurityException();
            input.get(salt);
        }
        var spec = new PBEKeySpec(password, salt, 600000, 256);
        try {
            var derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            var wrapping = new SecretKeySpec(derived, "AES");
            Arrays.fill(derived, (byte) 0);
            if (existing != null)
                return new VaultKeys(existing, crypt(false, wrapping, "master", Arrays.copyOfRange(existing, 20, CONFIG_SIZE)));
            byte[] key = random(32);
            byte[] config = ByteBuffer.allocate(CONFIG_SIZE).putInt(MAGIC).put(salt)
                    .put(crypt(true, wrapping, "master", key)).array();
            return new VaultKeys(config, key);
        } finally {
            spec.clearPassword();
        }
    }

    String seal(String session) throws Exception {
        byte[] raw = master.getEncoded();
        try {
            return AlbumPasswords.sealWith(ALIAS, FORMAT, session, encode(config) + "." + encode(raw));
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    static VaultKeys load(String session, String value) throws Exception {
        String pair = AlbumPasswords.openWith(ALIAS, FORMAT, session, value);
        int dot = pair.indexOf('.');
        return new VaultKeys(Base64.decode(pair.substring(0, dot), Base64.URL_SAFE),
                Base64.decode(pair.substring(dot + 1), Base64.URL_SAFE));
    }

    // 文件头和删除指令分域认证，服务器无法通过更名把普通文件变成删除指令。
    byte[] metadata(boolean encrypt, String uuid, byte[] data) throws GeneralSecurityException {
        return crypt(encrypt, master, "file/" + uuid, data);
    }

    String deletion(String uuid) throws GeneralSecurityException {
        return encode(crypt(true, master, "delete", uuid.getBytes(StandardCharsets.US_ASCII))) + ".del";
    }

    String deletedId(String name) throws GeneralSecurityException {
        if (name.length() != 90 || !name.endsWith(".del")) throw new GeneralSecurityException();
        byte[] data = Base64.decode(name.substring(0, 86), Base64.URL_SAFE);
        if (!encode(data).equals(name.substring(0, 86))) throw new GeneralSecurityException();
        String uuid = new String(crypt(false, master, "delete", data), StandardCharsets.US_ASCII);
        if (!VaultStore.validId(uuid)) throw new GeneralSecurityException();
        return uuid;
    }

    // 文件名认证条数，读取前就能确定缓冲区大小。随机 nonce 让并发发布互不覆盖。
    String indexName(int count) throws GeneralSecurityException {
        byte[] data = ByteBuffer.allocate(4).putInt(count).array();
        return "spidx1-" + encode(crypt(true, master, "index-name/1", data)) + ".del";
    }

    int indexCount(String name) throws GeneralSecurityException {
        if (name.length() != 54 || !name.startsWith("spidx1-") || !name.endsWith(".del")) return 0;
        String token = name.substring(7, 50);
        byte[] data = Base64.decode(token, Base64.URL_SAFE);
        if (!encode(data).equals(token)) return 0;
        return ByteBuffer.wrap(crypt(false, master, "index-name/1", data)).getInt();
    }

    byte[] deletionIndex(boolean encrypt, String name, byte[] data) throws GeneralSecurityException {
        return crypt(encrypt, master, "index/1/" + name, data);
    }

    private static byte[] crypt(boolean encrypt, SecretKey key, String purpose, byte[] input)
            throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        if (!encrypt && input.length < 28) throw new GeneralSecurityException();
        byte[] nonce = encrypt ? random(12) : Arrays.copyOf(input, 12);
        cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD((FORMAT + "/" + purpose).getBytes(StandardCharsets.UTF_8));
        if (!encrypt) return cipher.doFinal(input, 12, input.length - 12);
        return ByteBuffer.allocate(input.length + 28).put(nonce).put(cipher.doFinal(input)).array();
    }
}
