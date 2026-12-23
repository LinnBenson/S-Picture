package io.todu.spicture;

import android.content.Context;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.json.JSONObject;

/** 文件头包含加密的原件信息和文件密钥。后面直接拼接原有的分段密文。 */
final class VaultArchive {
    private static final int BLOCK = 1024, MAX = 65536;

    // 本机 info 已做过 Base64 编码，按其长度向上取整即可容纳原始 JSON 和认证标签。
    private static int headerSize(File dir) throws IOException {
        long size = new File(dir, "info").length();
        if (size <= 0 || size > MAX) throw new IOException();
        return ((int) size + BLOCK - 1) / BLOCK * BLOCK;
    }

    static long size(File dir) throws IOException {
        long length = new File(dir, "content").length();
        if (length <= 0) throw new IOException();
        return length + headerSize(dir);
    }

    static InputStream open(File dir, VaultKeys keys, long size) throws Exception {
        int length = headerSize(dir);
        File content = new File(dir, "content");
        if (length + content.length() != size) throw new IOException();
        String id = dir.getName();
        byte[] json = VaultStore.metadata(dir, id).getBytes(StandardCharsets.UTF_8);
        byte[] plain = new byte[length - 4 - 28];
        try {
            ByteBuffer.wrap(plain).putLong(size).putInt(json.length).put(json);
            byte[] header = ByteBuffer.allocate(length).putInt(length).put(keys.metadata(true, id, plain)).array();
            return new SequenceInputStream(new ByteArrayInputStream(header), new FileInputStream(content));
        } finally {
            Arrays.fill(json, (byte) 0);
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static JSONObject header(DataInputStream input, String id, VaultKeys keys, long total,
            int length) throws Exception {
        if (length < BLOCK || length > MAX || length % BLOCK != 0 || total <= length) throw new IOException();
        byte[] encrypted = new byte[length - 4];
        input.readFully(encrypted);
        byte[] plain = keys.metadata(false, id, encrypted);
        try {
            var data = ByteBuffer.wrap(plain);
            if (data.getLong() != total) throw new IOException();
            int count = data.getInt();
            if (count < 1 || count > data.remaining()) throw new IOException();
            return new JSONObject(new String(plain, data.position(), count, StandardCharsets.UTF_8));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    // 备份任务串行执行，上一轮进程被终止时可能留下未发布的密文。
    static void cleanPending(Context context) {
        WorkDirectories.prune(context, Long.MAX_VALUE, false);
    }

    static void restore(Context context, VaultKeys keys, Media item, TransferRead read,
            VaultRemote remote, TransferBytes bytes) throws Exception {
        String id = item.name.substring(0, 36);
        File root = VaultStore.root(context);
        File target = new File(root, id);
        File temp = WorkDirectories.create(context, WorkDirectories.RESTORE);
        try (var input = new DataInputStream(read.open(remote.server, item))) {
            int length = input.readInt();
            var metadata = header(input, id, keys, item.size, length);
            VaultStore.writeInfo(temp, "info", id, metadata);
            bytes.networkPayload(item.size - length, read::abort);
            try (var file = new FileOutputStream(new File(temp, "content"))) {
                bytes.copy(input, file);
                file.getFD().sync();
            }
            bytes.check();
            synchronized (VaultBackup.class) {
                if (new File(VaultBackup.pending(context, keys.id), id).exists()) return;
                if (!root.isDirectory() && !root.mkdirs()) throw new IOException();
                if (target.exists() || !temp.renameTo(target)) throw new IOException();
            }
        } finally {
            try {
                if (temp.exists()) {
                    VaultBackup.discard(temp);
                    temp.delete();
                }
            } finally {
                WorkDirectories.finish(temp);
            }
        }
    }
}
