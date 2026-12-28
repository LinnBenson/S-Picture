package io.todu.spicture;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.SftpException;

import java.io.*;

import jcifs.smb.SmbFile;

/** 在同一目录写入独立临时文件，关闭并核实后再改名，避免留下可见的半成品。 */
final class ServerUpload {
    private final Server server;
    private final ChannelSftp channel;
    private final String directory;
    private final java.util.ArrayList<ServerUpload> extras = new java.util.ArrayList<>();
    private boolean limited;
    private boolean fixedName;

    // 仅备份专属的写入器使用固定目标名，普通复制仍按原规则另存。
    ServerUpload forBackup() {
        fixedName = true;
        return this;
    }

    boolean fixedName() { return fixedName; }

    // 按本批文件数逐条打开 SFTP 独立通道。服务器拒绝扩容时，保留已经可用的通道。
    int prepareBatch(int width) {
        if (channel == null) return width;
        int target = Math.min(width, TransferBatch.MAX_FILES);
        while (!limited && extras.size() + 1 < target) {
            ChannelSftp extra = null;
            try {
                extra = (ChannelSftp) channel.getSession().openChannel("sftp");
                extra.connect(12000);
                var writer = new ServerUpload(server, extra, directory, conflicts);
                writer.fixedName = fixedName;
                extras.add(writer);
            } catch (com.jcraft.jsch.JSchException | IOException unavailable) {
                if (extra != null) extra.disconnect();
                limited = true;
            }
        }
        return Math.min(target, extras.size() + 1);
    }

    // 还原切换目录时只释放旧目录的附加通道，主通道由会话管理。
    void closeExtras() {
        for (var extra : extras) extra.channel.disconnect();
        extras.clear();
    }

    ServerUpload forSlot(int slot) {
        return slot == 0 || channel == null ? this : extras.get(slot - 1);
    }

    // 只在本批次复用已确认的冲突位置，候选名称仍需向服务器确认。
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> conflicts;

    // 查询与上传分阶段使用同一组通道，同一时刻每条 SFTP 通道只有一个使用者。
    Server.Entry lookup(String name) throws Exception {
        return server.backupEntry(directory, name, channel);
    }

    Server server() { return server; }

    boolean smbTarget() {
        return channel == null && server.dav == null;
    }

    int firstCandidate(String name) {
        return conflicts.getOrDefault(name, 0);
    }

    void conflict(String name, int index) {
        conflicts.merge(name, index + 1, Math::max);
    }

    ServerUpload(Server server, ChannelSftp channel, String directory) throws IOException {
        this(server, channel, directory, new java.util.concurrent.ConcurrentHashMap<>());
    }

    // 同一上传任务的各 SFTP 通道共用已确认的重名位置，最终选名仍由服务器确认。
    private ServerUpload(Server server, ChannelSftp channel, String directory,
            java.util.concurrent.ConcurrentHashMap<String, Integer> conflicts) throws IOException {
        this.conflicts = conflicts;
        this.server = server;
        this.channel = channel;
        this.directory = directory;
        if (!directory.startsWith("/") || !directory.endsWith("/") || directory.contains("/../")
                || directory.contains("/./") || unsafe(directory)
                || (server.dav == null && channel == null && directory.equals("/"))) throw new IOException();
    }

    private boolean unsafe(String value) {
        if (server.dav != null || channel != null) return value.contains("\\");
        return value.contains("*") || value.contains("?") || value.contains("\\")
                || value.contains("#") || value.contains("%") || value.contains(":");
    }

    void put(Media item, InputStream input, boolean verifyTarget, TransferBytes bytes) throws Exception {
        put(item, input, verifyTarget, bytes, 0);
    }

    void put(Media item, InputStream input, boolean verifyTarget, TransferBytes bytes, long modified) throws Exception {
        put(item, input, verifyTarget, bytes, modified, false, false);
    }

    // 加密文件使用不可变名称，不覆盖其他设备刚发布的同名文件。
    void putEncrypted(Media item, InputStream input, TransferBytes bytes) throws Exception {
        if (!fixedName) throw new IllegalStateException();
        put(item, input, false, bytes, 0, false, false);
    }

    Server.Entry putBackup(Media item, InputStream input, TransferBytes bytes, boolean replace) throws Exception {
        return put(item, input, false, bytes, 0, replace, true);
    }

    private Server.Entry put(Media item, InputStream input, boolean verifyTarget, TransferBytes bytes,
            long modified, boolean replace, boolean recordVersion) throws Exception {
        if (input == null) throw new IOException("无法读取原件");
        server.yieldBandwidth();
        var source = new UploadSource(input);
        try {
            var result = publish(item, source, verifyTarget, bytes, modified, replace, recordVersion);
            server.published();
            return result;
        } catch (Exception failure) {
            // 读取源文件失败时不能把中转目标误判为离线。
            if (!source.failed && !(failure instanceof EOFException) && !bytes.cancelled())
                server.transferFailed(failure);
            throw failure;
        }
    }

    private final class UploadSource extends FilterInputStream {
        volatile boolean failed;
        private long transferred;

        UploadSource(InputStream input) { super(input); }

        @Override public int read() throws IOException {
            try {
                return super.read();
            } catch (IOException failure) {
                failed = true;
                throw failure;
            }
        }

        @Override public int read(byte[] data, int offset, int length) throws IOException {
            try {
                int n = super.read(data, offset, length);
                if (n > 0) {
                    long before = transferred;
                    transferred += n;
                    if ((before >>> 20) != (transferred >>> 20)) server.yieldBandwidth();
                }
                return n;
            } catch (IOException failure) {
                failed = true;
                throw failure;
            }
        }
    }

    private Server.Entry publish(Media item, InputStream input, boolean verifyTarget, TransferBytes bytes,
            long modified, boolean replace, boolean recordVersion) throws Exception {
        String name = item.name;
        if (name.isEmpty() || name.startsWith(".") || name.contains("/") || unsafe(name))
            throw new IOException("文件名无效");
        String temp = directory + BackupParts.newName();
        if (server.dav != null) {
            server.dav.upload(item, input, verifyTarget, bytes, temp, directory, modified, this, replace);
            if (!recordVersion) return null;
            // WebDAV 的 MOVE 可能重建 ETag。发布成功后若无法读回，下次列目录再补记版本。
            try {
                return server.dav.fileEntry(directory + name, item.size);
            } catch (Exception unavailable) {
                return new Server.Entry(name, false, 0, item.size);
            }
        }
        // SMB 和 SFTP 同目录改名保留修改时间，复用校验大小时已取得的属性。
        long time = channel != null ? sftp(item, input, verifyTarget, bytes, temp, modified, replace)
                : smb(item, input, verifyTarget, bytes, temp, modified, replace);
        return recordVersion ? new Server.Entry(name, false, time, item.size) : null;
    }

    static String candidate(String name, int index) {
        if (index == 0) return name;
        int dot = name.lastIndexOf('.');
        if (dot < 0) dot = name.length();
        return name.substring(0, dot) + " (" + index + ")" + name.substring(dot);
    }

    ServerTransfer direct(String root) {
        return new ServerTransfer(server, channel, this, directory, root);
    }

    String available(String name, TransferBytes bytes) throws Exception {
        for (int i = firstCandidate(name); i < 10000; i++) {
            bytes.check();
            String path = directory + candidate(name, i);
            if (channel == null) {
                try (SmbFile file = server.smbFile(path)) {
                    if (!file.exists()) return path;
                }
            } else {
                try {
                    channel.lstat(SftpFiles.literal(path));
                } catch (SftpException e) {
                    if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return path;
                    throw e;
                }
            }
            conflict(name, i);
        }
        throw new IOException("同名文件过多");
    }

    private long smb(Media item, InputStream input, boolean verifyTarget, TransferBytes bytes, String temp, long modified,
            boolean replace) throws Exception {
        try (var slots = bytes.reserveUpload(server.smbUploadSetting); var file = server.smbFile(temp)) {
            file.createNewFile();
            boolean published = false;
            try {
                if (!SmbUpload.copy(server, file, input, bytes, item.size)) {
                    bytes.check();
                    try (var out = file.openOutputStream()) {
                        bytes.copy(input, out);
                    }
                }
                long time;
                // 重新打开以避开创建时的文件属性缓存。
                try (var written = server.smbFile(temp)) {
                    if (written.length() != item.size) throw new IOException();
                    time = fixedName ? written.lastModified() : 0;
                    if (verifyTarget) {
                        try (var in = written.openInputStream()) {
                            bytes.verify(in);
                        }
                    }
                }
                // 在临时文件上设置时间，避免覆盖完成后误改其他客户端的新版本。
                if (modified > 0) {
                    try {
                        file.setLastModified(modified);
                    } catch (IOException ignored) {
                        // 共享目录可能允许上传但禁止更改属性。
                    }
                }
                // 写临时文件可以并行，选名和无覆盖改名串行，避免不同原名生成同一候选。
                synchronized (this) {
                    try (var target = server.smbFile(fixedName ? directory + item.name : available(item.name, bytes))) {
                        bytes.check();
                        file.renameTo(target, replace);
                        published = true;
                        return time;
                    }
                }
            } finally {
                if (!published) file.delete();
            }
        }
    }

    private long sftp(Media item, InputStream input, boolean verifyTarget, TransferBytes bytes, String temp, long modified,
            boolean replace) throws Exception {
        boolean published = false;
        try {
            try (var out = channel.put(SftpFiles.literal(temp))) {
                bytes.copy(input, out);
            }
            var stored = channel.lstat(SftpFiles.literal(temp));
            if (stored.getSize() != item.size) throw new IOException();
            if (verifyTarget) {
                try (var in = channel.get(SftpFiles.literal(temp))) {
                    bytes.verify(in);
                }
            }
            // SFTP v3 以无符号秒数传输时间。
            long seconds = modified / 1000;
            if (seconds > 0 && seconds <= 0xffffffffL) {
                try {
                    channel.setMtime(SftpFiles.literal(temp), (int) seconds);
                } catch (SftpException ignored) {
                    // 服务端不支持 SETSTAT 时仍允许完成写入。
                }
            }
            // 各通道只并行写各自的临时文件，选名与改名使用同一把锁。
            synchronized (server) {
                String target = fixedName ? directory + item.name : available(item.name, bytes);
                bytes.check();
                if (replace) SftpFiles.replace(channel, temp, target);
                else SftpFiles.rename(channel, temp, target);
                published = true;
                return Integer.toUnsignedLong(stored.getMTime()) * 1000L;
            }
        } finally {
            if (!published) {
                try {
                    channel.rm(SftpFiles.literal(temp));
                } catch (SftpException ignored) {
                    // 断线时保留原始写入错误。
                }
            }
        }
    }
}
