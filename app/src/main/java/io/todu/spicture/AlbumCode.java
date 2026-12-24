package io.todu.spicture;

import java.io.*;
import java.util.Base64;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;

/** 只交换连接字段，不传本机的相册标识、封面 URI、授权或备份状态。 */
record AlbumCode(String name, String data, int depth, String password, boolean privateKey) {
    private static final String PREFIX = "SPicture:album:1:";
    private static final int LIMIT = 32768;

    // 按顺序保留候选地址，区分未保存密码和主动保存空密码。
    String encode() throws Exception {
        var config = new JSONArray(data);
        var addresses = AddressList.read(config);
        var raw = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(raw)) {
            out.writeUTF(name);
            out.writeBoolean(config.getBoolean(0));
            out.writeUTF(config.getString(1));
            out.writeUTF(config.getString(2));
            out.writeUTF(config.getString(3));
            out.writeBoolean(config.optBoolean(5));
            out.writeInt(depth);
            out.writeBoolean(privateKey);
            out.writeBoolean(password != null);
            if (password != null) out.writeUTF(password);
            out.writeInt(addresses.size() - 1);
            for (int i = 1; i < addresses.size(); i++) {
                var item = addresses.get(i);
                out.writeUTF(item.host());
                out.writeInt(item.port());
            }
        }
        if (raw.size() > LIMIT) throw new IOException();
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            raw.writeTo(gzip);
        }
        return PREFIX + Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    // 扫到的内容不可信。限制解压大小，按新建相册的规则重新解析地址和目录。
    static AlbumCode decode(String text) throws Exception {
        if (text == null || !text.startsWith(PREFIX) || text.length() > 3000) throw new IOException();
        byte[] packed = Base64.getDecoder().decode(text.substring(PREFIX.length()));
        var raw = new ByteArrayOutputStream();
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(packed))) {
            byte[] buffer = new byte[1024];
            for (int n; (n = gzip.read(buffer)) != -1; ) {
                if (raw.size() + n > LIMIT) throw new IOException();
                raw.write(buffer, 0, n);
            }
        }
        var in = new DataInputStream(new ByteArrayInputStream(raw.toByteArray()));
        String name = in.readUTF().trim();
        boolean ssh = in.readBoolean();
        String address = in.readUTF();
        String user = in.readUTF();
        String path = in.readUTF();
        boolean literal = in.readBoolean();
        int depth = in.readInt();
        boolean key = in.readBoolean();
        String password = in.readBoolean() ? in.readUTF() : null;
        int count = in.readInt();
        var first = Endpoint.saved(address, ssh);
        if (name.isEmpty() || depth < 0 || depth > ScanRange.ALL || count < 0
                || key && (!ssh || password != null)
                || first.base() != null && (ssh || !first.base().isHttps())
                || !path.startsWith("/") || !path.endsWith("/") || path.contains("//")
                || path.contains("/../") || path.contains("/./") || path.contains("\\")
                || !ssh && first.base() == null && path.equals("/")) throw new IOException();
        for (String field : new String[]{name, user, address, path})
            if (field.chars().anyMatch(Character::isISOControl)) throw new IOException();
        var config = new JSONArray().put(ssh).put(first.address(ssh)).put(user).put(path).put("").put(literal);
        var extra = new JSONArray();
        for (int i = 0; i < count; i++) extra.put(new JSONArray().put(in.readUTF()).put(in.readInt()));
        if (count > 0) config.put(extra);
        if (in.read() != -1) throw new IOException();
        AddressList.read(config);
        return new AlbumCode(name, config.toString(), depth, password, key);
    }
}
