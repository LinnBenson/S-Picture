package io.todu.spicture;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.StructStat;

import java.io.*;
import java.util.concurrent.Callable;

/** 服务器优先只修改已获写权限的原件。下载和备份完成后才进入不可中断的写回阶段。 */
final class BackupReplacement {
    static Uri replace(Context context, Media remote, Media local, String album, TransferBytes bytes,
            Uri folder, Callable<InputStream> source) throws Exception {
        if (!local.name.equals(remote.name)) throw new IOException("文件名已变化");
        Uri target = folder == null ? local.uri : AlbumAccess.child(folder, local.name);
        // rw 不截断文件。拒绝写入时不打开网络流，也不反向上传。
        try (var descriptor = context.getContentResolver().openFileDescriptor(target, "rw")) {
            if (descriptor == null) throw new IOException("无法打开原件");
            var fd = descriptor.getFileDescriptor();
            StructStat before = Os.fstat(fd);
            if (before.st_size != local.size || local.fileModified > 0 && before.st_mtime != local.fileModified)
                throw new IOException("本机文件已变化");
            stage(context, album, local, remote, descriptor, before, bytes, source);
        }
        return MediaDestination.scan(context, MediaStore.getVolumeName(local.uri), album, remote);
    }

    private static void stage(Context context, String album, Media local, Media remote,
            ParcelFileDescriptor descriptor, StructStat before, TransferBytes bytes,
            Callable<InputStream> source) throws Exception {
        File dir = WorkDirectories.create(context, WorkDirectories.EDIT);
        File incoming = new File(dir, "input.download");
        File copy = new File(dir, "input.rollback");
        File recovery = new File(dir, "original");
        try {
            if (dir.getUsableSpace() - remote.size < local.size) throw new IOException("存储空间不足");
            try (var input = source.call(); var out = new FileOutputStream(incoming)) {
                bytes.copy(input, out);
            }
            if (incoming.length() != remote.size) throw new IOException("下载不完整");
            var fd = descriptor.getFileDescriptor();
            byte[] buffer = new byte[128 * 1024];
            try (var out = new FileOutputStream(copy)) {
                for (long offset = 0; offset < local.size;) {
                    bytes.check();
                    int count = Os.pread(fd, buffer, 0, (int) Math.min(buffer.length, local.size - offset), offset);
                    if (count <= 0) throw new EOFException();
                    out.write(buffer, 0, count);
                    offset += count;
                }
                out.getFD().sync();
            }
            MediaDestination.checkOriginal(context, local, album);
            var now = Os.fstat(fd);
            if (before.st_size != now.st_size || !before.st_mtim.equals(now.st_mtim)
                    || !before.st_ctim.equals(now.st_ctim)) throw new IOException("本机文件已变化");
            bytes.check();
            if (!copy.renameTo(recovery)) throw new IOException("无法保护原件");
            try {
                write(fd, incoming, buffer);
            } catch (Exception failure) {
                // 回滚失败时保留私有恢复副本，清缓存不能移除它。
                write(fd, recovery, buffer);
                PhotoTimes.restore(descriptor, before.st_mtime * 1000L);
                recovery.delete();
                throw failure;
            }
            recovery.delete();
        } finally {
            incoming.delete();
            copy.delete();
            dir.delete();
            WorkDirectories.finish(dir);
        }
    }

    private static void write(FileDescriptor fd, File file, byte[] buffer) throws Exception {
        long position = 0;
        try (var input = new FileInputStream(file)) {
            for (int n; (n = input.read(buffer)) != -1;) {
                for (int start = 0; start < n;) {
                    int written = Os.pwrite(fd, buffer, start, n - start, position);
                    if (written <= 0) throw new IOException("写入失败");
                    position += written;
                    start += written;
                }
            }
        }
        if (position != file.length()) throw new EOFException();
        Os.ftruncate(fd, position);
        Os.fsync(fd);
    }
}
