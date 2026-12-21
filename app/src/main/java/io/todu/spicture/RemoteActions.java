package io.todu.spicture;

import android.content.*;

import androidx.core.content.FileProvider;

import com.jcraft.jsch.*;

import java.io.*;

/** 仅分享应用下载的单个缓存文件，接收应用没有目录或写入权限。 */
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

    static void share(Gallery g, Media item) {
        File file = localFile(g, item);
        if (file == null || !file.isFile()) {
            g.toast("请等待文件加载完成后重试");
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
        if (error instanceof WebDav.MissingVersion) return "无法核实 WebDAV 文件版本，已保留原件";
        if (error instanceof WebDav.Failure) return error.getMessage();
        if (error instanceof Changed) return "文件已变化或无法安全删除，请重新打开相册";
        if (error instanceof SftpException e && e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED
                || error instanceof jcifs.smb.SmbException smb
                        && smb.getNtStatus() == jcifs.smb.NtStatus.NT_STATUS_ACCESS_DENIED)
            return "没有删除此服务器文件的权限";
        return "无法确认删除结果，请重新打开相册核实";
    }

    static final class Changed extends IOException {}
}
