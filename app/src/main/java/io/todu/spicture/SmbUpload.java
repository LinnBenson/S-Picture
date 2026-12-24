package io.todu.spicture;

import java.io.IOException;
import java.io.InputStream;

import jcifs.SmbConstants;
import jcifs.smb.SmbFile;
import jcifs.smb.SmbTreeHandleInternal;

/** 只处理已独占创建的临时文件，最终长度检查和无覆盖改名仍由 ServerUpload 负责。 */
final class SmbUpload {
    private static final int SHARE = SmbConstants.FILE_SHARE_READ | SmbConstants.FILE_SHARE_WRITE;

    static boolean copy(Server server, SmbFile file, InputStream input, TransferBytes bytes, long size) throws IOException {
        int lanes = bytes.uploadLanes();
        if (server.yieldBandwidth()) lanes = Math.min(2, lanes);
        if (lanes < 2) return false;
        int block = blockSize(file);
        if (block <= 0) return false;
        long started = System.nanoTime();
        var window = new UploadWindow(server, () -> open(file), bytes, block, lanes);
        boolean copied = false;
        try (window) {
            copied = window.copy(input, size);
            return copied;
        } finally {
            // 仅显式开启诊断时记录写入阶段，不记录文件名、路径和账号。
            if (android.util.Log.isLoggable("SmbUpload", android.util.Log.DEBUG))
                android.util.Log.d("SmbUpload", "字节=" + size + " 分块=" + block
                        + " 句柄=" + window.peak() + " 分块完成=" + copied
                        + " 耗时毫秒=" + (System.nanoTime() - started) / 1_000_000);
        }
    }

    private static int blockSize(SmbFile file) {
        try (var tree = file.getTreeHandle()) {
            if (!(tree instanceof SmbTreeHandleInternal handle) || !tree.isSMB2()) return 0;
            // jcifs-ng 2.1.10 随机写入从协商长度中预留 70 字节。向下对齐避免拆成尾部小包。
            int size = Math.min(handle.getSendBufferSize(), handle.getConfig().getSendBufferSize());
            return (Math.min(size, 65535) - 70) & ~1023;
        } catch (IOException unavailable) {
            return 0;
        }
    }

    private static UploadWindow.Writer open(SmbFile file) throws IOException {
        var handle = file.openRandomAccess("rw", SHARE);
        return new UploadWindow.Writer() {
            @Override public void write(long position, byte[] data, int count) throws IOException {
                handle.seek(position);
                handle.write(data, 0, count);
                if (handle.getFilePointer() != position + count) throw new IOException("写入长度不符");
            }

            @Override public void close() throws IOException {
                handle.close();
            }
        };
    }
}
