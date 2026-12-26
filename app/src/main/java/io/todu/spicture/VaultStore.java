package io.todu.spicture;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Base64;

import com.google.crypto.tink.StreamingAead;
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming;
import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

/** 每份原件使用独立的随机密钥。密钥和来源信息一起由 Android 密钥库加密，不存入缓存。 */
final class VaultStore {
    static final String TITLE = "加密相册";
    static final String FALLBACK = MediaDestination.BASE;
    private static final String ALIAS = "spicture.vault.v1";
    private static final String FORMAT = "spicture-vault-v1";

    record Entry(File directory, String path, String volume, String album, String source,
                 long taken, long modified, StreamingAead cipher) {
        File data() { return new File(directory, "content"); }
        byte[] binding() { return directory.getName().getBytes(StandardCharsets.UTF_8); }

        InputStream input() throws IOException {
            var file = new FileInputStream(data());
            try {
                return cipher.newDecryptingStream(file, binding());
            } catch (Exception failure) {
                file.close();
                throw new IOException(failure);
            }
        }

        // 调用方已成功发布并回读目标文件。先删除密文，避免失败时丢失解密所需的信息。
        void remove() throws IOException {
            if (!data().delete()) throw new IOException();
            new File(directory, "info").delete();
            directory.delete();
        }
    }

    // 导入和还原校验都要求系统提供原始字节，不接受位置脱敏或视频转码后的内容。
    static AssetFileDescriptor original(ContentResolver resolver, Uri uri) throws IOException {
        var options = new android.os.Bundle();
        if (android.os.Build.VERSION.SDK_INT >= 31)
            options.putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true);
        var file = resolver.openTypedAssetFileDescriptor(MediaStore.setRequireOriginal(uri), "*/*", options);
        if (file == null) throw new FileNotFoundException();
        return file;
    }

    static File root(android.content.Context g) {
        return new File(g.getNoBackupFilesDir(), "vault");
    }

    static boolean occupied(Gallery g) {
        File root = root(g);
        if (!root.exists()) return false;
        File[] entries = root.listFiles();
        if (entries == null) return true;
        for (File dir : entries) if (new File(dir, "content").exists()) return true;
        return false;
    }

    static void writeInfo(File dir, String name, JSONObject json) throws Exception {
        writeInfo(dir, name, dir.getName(), json);
    }

    static void writeInfo(File dir, String name, String id, JSONObject json) throws Exception {
        try (var file = new FileOutputStream(new File(dir, name));
             var out = new DataOutputStream(file)) {
            out.writeUTF(AlbumPasswords.sealWith(ALIAS, FORMAT, id, json.toString()));
            out.flush();
            file.getFD().sync();
        }
    }

    static boolean validId(String id) {
        if (id.length() != 36) return false;
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static String metadata(File dir, String id) throws Exception {
        try (var in = new DataInputStream(new FileInputStream(new File(dir, "info")))) {
            return AlbumPasswords.openWith(ALIAS, FORMAT, id, in.readUTF());
        }
    }

    private static Media read(File dir, Gallery gallery) throws Exception {
        var json = new JSONObject(metadata(dir, dir.getName()));
        byte[] key = Base64.decode(json.getString("key"), Base64.NO_WRAP);
        var cipher = new AesGcmHkdfStreaming(key, "HmacSha256", 32, 65536, 0);
        Arrays.fill(key, (byte) 0);
        long albumTime = json.optLong("time", 0);
        var entry = new Entry(dir, json.getString("path"), json.getString("volume"),
                json.getString("album"), json.getString("source"), json.optLong("taken", 0),
                json.optLong("modified", json.getString("album").isEmpty() ? 0 : albumTime), cipher);
        // 旧相册只在首次缺尺寸时补读，在提交列表前确定卡片高度。
        if (gallery != null && (json.getInt("width") <= 0 || json.getInt("height") <= 0)
                && dimensions(gallery, entry, entry.data(), json)) {
            File temp = null;
            try {
                temp = File.createTempFile("info-", ".tmp", dir);
                writeInfo(dir, temp.getName(), json);
                android.system.Os.rename(temp.getPath(), new File(dir, "info").getPath());
                syncDirectory(dir);
            } catch (Exception ignored) {
                // 写回失败仍可用内存中的比例浏览。
            } finally {
                if (temp != null) temp.delete();
            }
        }
        // 保留导入前的相册时间，缺失时只用原件的修改时间，不使用密文的写入时间。
        if (albumTime <= 0) albumTime = entry.taken() > 0 ? entry.taken() : entry.modified();
        Uri uri = VaultProvider.uri();
        var item = new Media(uri, json.getString("name"), TITLE, json.getString("mime"),
                albumTime, json.getLong("size"), json.getInt("width"),
                json.getInt("height"), json.optBoolean("favorite"), false);
        item.hasCaptureTime = entry.taken() > 0;
        item.duration = json.getLong("duration");
        item.scope = "vault";
        item.vault = entry;
        return item;
    }

    // 从本地密文按需读文件头，避免重复下载或写出明文副本。
    private static boolean dimensions(Gallery g, Entry entry, File content, JSONObject json) {
        try (var fd = VaultProvider.descriptor(g, entry, content, json.getLong("size"), () -> true)) {
            var size = VaultDimensions.read(fd.getFileDescriptor(), json.getString("mime"));
            if (size.getWidth() <= 0 || size.getHeight() <= 0) return false;
            json.put("width", size.getWidth()).put("height", size.getHeight());
            return true;
        } catch (Exception unavailable) {
            // 元数据不完整时保留原件，仍按正常流程校验密文。
            return false;
        }
    }

    record Contents(List<Media> items, int errors) {}

    static Contents list(Gallery g) throws IOException {
        var items = new ArrayList<Media>();
        int errors = 0;
        File root = root(g);
        if (!root.exists()) return new Contents(items, 0);
        File[] dirs = root.listFiles();
        if (dirs == null) throw new IOException();
        for (File dir : dirs) {
            if (!new File(dir, "content").isFile()) {
                WorkDirectories.abandonedImport(dir, System.currentTimeMillis() - CacheCleanup.GRACE);
                continue;
            }
            try {
                items.add(read(dir, g));
            } catch (Exception failure) {
                errors++;
            }
        }
        items.sort(Comparator.comparingLong((Media m) -> m.time).reversed());
        return new Contents(items, errors);
    }

    // 目录项也要持久化，防止突然断电时只剩下已删除原件的记录。
    private static void syncDirectory(File dir) throws android.system.ErrnoException {
        var fd = android.system.Os.open(dir.getPath(),
                android.system.OsConstants.O_RDONLY, 0);
        try {
            android.system.Os.fsync(fd);
        } finally {
            android.system.Os.close(fd);
        }
    }

    // 先落盘，再重新读取受保护的元数据并逐字节校验。未完成的目录不出现在相册里。
    static void add(Gallery g, Media item, InputStream in, String album, String source,
                    long modified, TransferBytes bytes) throws Exception {
        File dir = new File(root(g), UUID.randomUUID().toString());
        WorkDirectories.beginImport(dir);
        File part = new File(dir, "pending");
        boolean published = false;
        try {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            var json = new JSONObject().put("key", Base64.encodeToString(key, Base64.NO_WRAP))
                    .put("name", item.name).put("mime", item.mime).put("time", item.time)
                    .put("width", item.width).put("height", item.height).put("size", item.size)
                    .put("duration", item.duration).put("path", item.path)
                    .put("taken", item.hasCaptureTime ? item.time : 0).put("modified", modified)
                    .put("favorite", item.favorite)
                    .put("volume", item.remote == null ? MediaStore.getVolumeName(item.uri) : "")
                    .put("album", album).put("source", source);
            Arrays.fill(key, (byte) 0);
            writeInfo(dir, "info", json);
            Entry entry = read(dir, null).vault;
            try (var file = new FileOutputStream(part);
                 var out = entry.cipher.newEncryptingStream(file, entry.binding())) {
                bytes.copy(in, out);
            }
            try (var file = new RandomAccessFile(part, "rw")) {
                file.getFD().sync();
            }
            if ((item.remote != null || item.width <= 0 || item.height <= 0)
                    && dimensions(g, entry, part, json))
                writeInfo(dir, "info", json);
            Entry verified = read(dir, null).vault;
            try (var file = new FileInputStream(part);
                 var check = verified.cipher.newDecryptingStream(file, verified.binding())) {
                bytes.verify(check);
            }
            bytes.check();
            if (!part.renameTo(entry.data())) throw new IOException();
            published = true;
            syncDirectory(dir);
            syncDirectory(root(g));
            syncDirectory(g.getNoBackupFilesDir());
        } finally {
            if (!published) {
                part.delete();
                new File(dir, "info").delete();
                dir.delete();
            }
            WorkDirectories.finish(dir);
        }
    }
}
