package io.todu.spicture;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.model.FileLoader;
import com.bumptech.glide.load.model.ModelLoader;
import com.bumptech.glide.load.model.ModelLoaderFactory;
import com.bumptech.glide.load.model.MultiModelLoaderFactory;
import com.google.crypto.tink.StreamingAead;
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

/** 可重复使用的缩略图和网络封面统一加密，切换相册锁时无需遍历或重写文件。 */
final class CacheCipher implements ModelLoaderFactory<File, InputStream>,
        FileLoader.FileOpener<InputStream> {
    private static final String SLOT = "cacheKey";
    private static StreamingAead cipher;
    private static Context app;

    static void install(Glide glide, Context context) {
        app = context.getApplicationContext();
        glide.getRegistry().prepend(File.class, InputStream.class, new CacheCipher());
    }

    // 仅在工作线程首次使用时解封随机缓存密钥。密钥由系统密钥库保护。
    private static synchronized StreamingAead init() throws GeneralSecurityException, IOException {
        if (cipher != null) return cipher;
        var prefs = app.getSharedPreferences("cache_keys", Context.MODE_PRIVATE);
        String wrapped = prefs.getString(SLOT, null);
        byte[] key;
        if (wrapped == null) {
            key = new byte[32];
            new SecureRandom().nextBytes(key);
            String value = AlbumPasswords.seal(SLOT, "v1", Base64.encodeToString(key, Base64.NO_WRAP));
            if (!prefs.edit().putString(SLOT, value).commit()) throw new IOException();
        } else {
            key = Base64.decode(AlbumPasswords.open(SLOT, "v1", wrapped), Base64.NO_WRAP);
        }
        cipher = new AesGcmHkdfStreaming(key, "HmacSha256", 32, 65536, 0);
        return cipher;
    }

    // 写临时文件时绑定最终文件名，防止不同媒体的缓存被互换。
    static OutputStream output(File temp, File target) throws IOException {
        var out = new FileOutputStream(temp);
        try {
            return init().newEncryptingStream(out, target.getName().getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            out.close();
            throw new IOException(e);
        }
    }

    static InputStream input(File file) throws IOException {
        var in = new FileInputStream(file);
        try {
            return init().newDecryptingStream(in, file.getName().getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            in.close();
            throw new IOException(e);
        }
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        int n;
        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
    }

    static Object cover(Uri uri) {
        if (uri != null && "file".equals(uri.getScheme()) && uri.getPath() != null
                && uri.getPath().endsWith(".sealed.media")) return new File(uri.getPath());
        return uri;
    }

    @Override
    public ModelLoader<File, InputStream> build(MultiModelLoaderFactory factory) {
        return new FileLoader<InputStream>(this) {
            @Override
            public boolean handles(File file) {
                String name = file.getName();
                return name.endsWith(".sealed.thumb") || name.endsWith(".sealed.media");
            }
        };
    }

    @Override public void teardown() {}
    @Override public Class<InputStream> getDataClass() { return InputStream.class; }
    @Override public void close(InputStream data) throws IOException { data.close(); }

    @Override
    public InputStream open(File file) throws FileNotFoundException {
        try {
            return input(file);
        } catch (IOException e) {
            var failure = new FileNotFoundException();
            failure.initCause(e);
            throw failure;
        }
    }
}
