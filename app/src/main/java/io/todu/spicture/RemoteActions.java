package io.todu.spicture;

import android.content.*;

import androidx.core.content.FileProvider;

import com.jcraft.jsch.*;

import java.io.*;

/** 网络原件的缓存读取和分享。对外分享只授予单个文件的读取权限。 */
final class RemoteActions {
    static File localFile(Gallery g, Media item) {
        var uri = item.uri;
        if (uri == null || !"file".equals(uri.getScheme())) return null;
        File file = new File(uri.getPath());
        return RemoteDownloads.directory(g).equals(file.getParentFile())
                        && file.getName().startsWith("remote-")
                ? file
                : null;
    }

    // 只复用当前媒体对象持有的完整原件，打开文件后即使缓存被清理也可继续读取。
    static InputStream transferInput(Gallery g, Server server, Media item, ReadCancellation signal)
            throws Exception {
        return transferInput(g, server, item, signal, null);
    }

    static InputStream transferInput(Gallery g, Server server, Media item, ReadCancellation signal,
            TransferRead transfer) throws Exception {
        if (signal.getAsBoolean()) throw new InterruptedIOException();
        File cached = item.size > 0 && (item.time > 0 || WebDav.strong(item.remoteTag))
                ? DownloadCache.acquire(g, item) : null;
        if (cached != null) {
            boolean opened = false;
            try {
                server.checkVersion(item);
                if (signal.getAsBoolean()) throw new InterruptedIOException();
                try {
                    var input = new FilterInputStream(new FileInputStream(cached)) {
                        private boolean closed;

                        @Override public synchronized void close() throws IOException {
                            if (closed) return;
                            closed = true;
                            try {
                                super.close();
                            } finally {
                                DownloadCache.release(g, cached);
                            }
                        }
                    };
                    opened = true;
                    return input;
                } catch (FileNotFoundException cleared) {
                    // 系统可能刚好回收了副本，改从原路径读取。
                }
            } finally {
                if (!opened) DownloadCache.release(g, cached);
            }
        }
        if (signal.getAsBoolean()) throw new InterruptedIOException();
        if (transfer != null) return transfer.open(server, item);
        var source = server.source(item.remote, item.size, signal).observe(item);
        return new FilterInputStream(source.input()) {
            @Override public void close() throws IOException {
                source.close();
            }
        };
    }

    static void share(Gallery g, Media item) {
        File file = localFile(g, item);
        if (file == null || !file.isFile()) {
            g.toast("文件加载中，请稍后再试");
            return;
        }
        try {
            var uri = FileProvider.getUriForFile(g, g.getPackageName() + ".files", file, item.name);
            var send =
                    new Intent(Intent.ACTION_SEND)
                            .setType(item.mime)
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(item.name, uri));
            g.startActivity(Intent.createChooser(send, "分享"));
            DownloadCache.shared(g, java.util.List.of(item));
            if (g.viewer != null) g.viewer.originals.keepShared(item);
        } catch (RuntimeException failure) {
            g.toast("无法分享此文件");
        }
    }

    static String failure(Exception error) {
        if (error instanceof WebDav.MissingVersion) return "无法确认 WebDAV 文件版本，已保留原件";
        if (error instanceof WebDav.Failure) return error.getMessage();
        if (error instanceof Changed) return "文件已更改或无法安全删除，请重开相册";
        if (error instanceof SftpException e && e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED
                || error instanceof jcifs.smb.SmbException smb
                        && smb.getNtStatus() == jcifs.smb.NtStatus.NT_STATUS_ACCESS_DENIED)
            return "无权删除此服务器文件";
        return "删除结果未知，请重新打开相册";
    }

    static final class Changed extends IOException {}
}
