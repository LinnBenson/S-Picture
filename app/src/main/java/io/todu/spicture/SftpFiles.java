package io.todu.spicture;

import com.jcraft.jsch.ChannelSftp;
import java.io.IOException;

/** JSch 的路径参数默认按通配模式解释，应用传入的始终是实际文件名。 */
final class SftpFiles {
    static final int SAMPLE = 8192;

    static byte[] sample(byte[] buffer, long length) {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            hash.update(buffer, 0, (int) Math.min(length, SAMPLE));
            return hash.digest();
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static byte[] header(ChannelSftp channel, Media item) throws Exception {
        byte[] data = new byte[(int) Math.min(item.size, SAMPLE)];
        try (var in = new java.io.DataInputStream(channel.get(literal(item.remote)))) {
            in.readFully(data);
        }
        return sample(data, item.size);
    }

    static String literal(String path) {
        return path.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?");
    }

    // JSch 0.2.24 没有公开的扩展开关。只调整写入通道，升级依赖后若字段变化则拒绝覆盖式改名。
    static void rename(ChannelSftp channel, String from, String to) throws Exception {
        if ("1".equals(channel.getExtension("posix-rename@openssh.com"))) {
            var flag = ChannelSftp.class.getDeclaredField("extension_posix_rename");
            flag.setAccessible(true);
            if (flag.getBoolean(channel)) flag.setBoolean(channel, false);
            if (flag.getBoolean(channel)) throw new IOException("服务器不支持安全改名");
        }
        channel.rename(literal(from), literal(to));
    }
}
