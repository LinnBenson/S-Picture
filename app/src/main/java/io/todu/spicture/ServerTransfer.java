package io.todu.spicture;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.SftpException;

import java.io.IOException;

/** 只在独立的目标会话执行同账号、同卷操作。结果未知时禁止再次提交。 */
final class ServerTransfer {
    private final Server target;
    private final ChannelSftp channel;
    private final ServerUpload writer;
    private final String directory, root;

    ServerTransfer(Server target, ChannelSftp channel, ServerUpload writer, String directory, String root) {
        this.target = target;
        this.channel = channel;
        this.writer = writer;
        this.directory = directory;
        this.root = root;
    }

    // 返回 false 表示尚未提交或服务端明确不支持，可安全切回流式传输。
    boolean run(Media item, boolean move, TransferBytes bytes) throws Exception {
        target.yieldBandwidth();
        try {
            boolean complete = submit(item, move, bytes);
            if (complete) target.published();
            return complete;
        } catch (Exception failure) {
            if (!bytes.cancelled()) target.transferFailed(failure);
            throw failure;
        }
    }

    private boolean unsupported;

    boolean unsupported() { return unsupported; }

    private boolean submit(Media item, boolean move, TransferBytes bytes) throws Exception {
        if (!target.sameVolume(item, directory) || !target.validFolderName(item.name)
                || item.time <= 0 && !WebDav.strong(item.remoteTag)) return false;
        if (!move && channel != null) return false;
        bytes.check();
        target.checkPath(item, root);
        if (!move || target.dav != null) target.checkVersion(item);
        bytes.check();
        if (target.dav != null) {
            unsupported = !target.dav.transfer(item, directory, move, bytes);
            return !unsupported;
        }
        if (channel != null) {
            String path = writer.available(item.name, bytes);
            target.checkVersion(item);
            bytes.check();
            try {
                SftpFiles.rename(channel, item.remote, path);
            } catch (SftpException error) {
                if (error.id == ChannelSftp.SSH_FX_OP_UNSUPPORTED) return false;
                // 跨文件系统的重命名常只返回通用错误，先确认源仍在且目标未创建。
                if (error.id != ChannelSftp.SSH_FX_FAILURE) throw error;
                target.checkVersion(item);
                try {
                    channel.lstat(SftpFiles.literal(path));
                } catch (SftpException missing) {
                    if (missing.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return false;
                }
                throw error;
            }
            return true;
        }
        try (var source = target.smbFile(item.remote)) {
            if (move) {
                try (var dest = target.smbFile(writer.available(item.name, bytes))) {
                    target.checkVersion(item);
                    bytes.check();
                    source.renameTo(dest, false);
                } catch (jcifs.smb.SmbException error) {
                    // 不支持重命名或跨设备时允许中转；断线及超时不能推断移动结果。
                    int status = error.getNtStatus();
                    if (status == jcifs.smb.NtStatus.NT_STATUS_NOT_IMPLEMENTED
                            || status == 0xC00000BB || status == 0xC00000D4) return false;
                    throw error;
                }
            } else {
                copySmb(item, source, bytes);
            }
        }
        return true;
    }

    private void copySmb(Media item, jcifs.smb.SmbFile source, TransferBytes bytes) throws Exception {
        String path = directory + BackupParts.newName();
        try (var temp = target.smbFile(path)) {
            boolean published = false;
            try {
                // jcifs 在同一共享优先使用服务端复制，不支持时由库分块复制。
                source.copyTo(temp);
                bytes.check();
                try (var written = target.smbFile(path)) {
                    if (written.length() != item.size) throw new IOException();
                }
                target.checkVersion(item);
                try (var dest = target.smbFile(writer.available(item.name, bytes))) {
                    bytes.check();
                    temp.renameTo(dest, false);
                    published = true;
                }
            } finally {
                if (!published) {
                    try {
                        temp.delete();
                    } catch (IOException ignored) {
                        // 连接中断时保留最初的错误。
                    }
                }
            }
        }
    }
}
