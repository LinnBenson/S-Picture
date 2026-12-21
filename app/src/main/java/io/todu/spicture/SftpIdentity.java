package io.todu.spicture;

import com.jcraft.jsch.JSch;
import com.jcraft.jsch.KeyPair;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 解析和签名均交给 JSch。每条连接独享身份列表，避免向其他服务器尝试同一把密钥。 */
final class SftpIdentity {
    static final class Invalid extends IOException {
        Invalid(String message) { super(message); }
    }

    // Android 不使用多版本 JAR 中的 Java 15 实现，沿用项目已有的 BC 实现。
    static {
        JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519");
        JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA");
    }

    private final byte[] encoded;
    final boolean encrypted;

    private SftpIdentity(byte[] encoded, boolean encrypted) {
        this.encoded = encoded;
        this.encrypted = encrypted;
    }

    static SftpIdentity read(InputStream in) throws IOException {
        if (in == null) throw new IOException();
        byte[] buffer = new byte[65537];
        try {
            int size = 0;
            while (size < buffer.length) {
                int n = in.read(buffer, size, buffer.length - size);
                if (n < 0) break;
                size += n;
            }
            if (size == buffer.length) throw new Invalid("私钥文件过大");
            return parse(Arrays.copyOf(buffer, size));
        } finally {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    static SftpIdentity parse(byte[] encoded) throws Invalid {
        byte[] copy = encoded.clone();
        KeyPair pair = null;
        try {
            pair = KeyPair.load(new JSch(), copy, null);
            if (pair == null) throw new IllegalArgumentException();
            return new SftpIdentity(encoded, pair.isEncrypted());
        } catch (Exception failure) {
            throw new Invalid("无法识别私钥，请选择 OpenSSH 或 PEM 私钥文件");
        } finally {
            if (pair != null) pair.dispose();
            Arrays.fill(copy, (byte) 0);
        }
    }

    byte[] copy() { return encoded.clone(); }

    void install(JSch client, String passphrase) throws Invalid {
        if (encrypted && passphrase.isEmpty()) throw new Invalid("请输入私钥口令");
        byte[] bytes = copy();
        byte[] pass = encrypted ? passphrase.getBytes(StandardCharsets.UTF_8) : null;
        try {
            client.addIdentity("S Picture", bytes, null, pass);
            var identities = client.getIdentityRepository().getIdentities();
            if (identities.size() != 1 || identities.get(0).isEncrypted()
                    || identities.get(0).getPublicKeyBlob() == null) throw new IllegalArgumentException();
        } catch (Exception failure) {
            throw new Invalid(encrypted ? "私钥口令不正确或加密格式不支持" : "私钥不可用或格式不支持");
        } finally {
            Arrays.fill(bytes, (byte) 0);
            if (pass != null) Arrays.fill(pass, (byte) 0);
        }
    }
}
