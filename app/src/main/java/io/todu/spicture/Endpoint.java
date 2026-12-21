package io.todu.spicture;

/** 新表单和旧相册共用同一解析规则。配置仍在原地址字段保存主机及非默认端口。 */
record Endpoint(String host, int port, okhttp3.HttpUrl base) {
    static Endpoint saved(String address, boolean ssh) {
        return address.contains("://") ? web(address, "") : parse(address, "", ssh);
    }

    // 服务器路径是相册的虚拟根，目录选择器只能在根以下浏览。
    static Endpoint web(String address, String input) {
        String url = address.contains("://") ? address : "https://" + address;
        var base = okhttp3.HttpUrl.parse(url);
        if (base == null || !base.username().isEmpty() || !base.password().isEmpty()
                || base.query() != null || base.fragment() != null)
            throw new IllegalArgumentException("请填写 WebDAV 地址，账号和密码单独填写");
        var builder = base.newBuilder();
        if (!input.isEmpty()) builder.port(number(input));
        if (!base.encodedPath().endsWith("/")) builder.addPathSegment("");
        base = builder.build();
        return new Endpoint(base.host(), base.port(), base);
    }

    static int defaultPort(boolean ssh) {
        return ssh ? 22 : 445;
    }

    static Endpoint parse(String address, String input, boolean ssh) {
        String[] parts = address.trim().split(":", -1);
        if (parts.length > 2 || !parts[0].matches("[a-zA-Z0-9.-]+"))
            throw new IllegalArgumentException("请检查服务器地址");
        int port = parts.length == 2 ? number(parts[1]) : defaultPort(ssh);
        if (!input.trim().isEmpty()) {
            int entered = number(input.trim());
            if (parts.length == 2 && entered != port) throw new IllegalArgumentException("两个端口不一致");
            port = entered;
        }
        return new Endpoint(parts[0], port, null);
    }

    private static int number(String value) {
        int port = value.matches("[0-9]{1,5}") ? Integer.parseInt(value) : 0;
        if (port < 1 || port > 65535) throw new IllegalArgumentException("端口范围为 1–65535");
        return port;
    }

    String address(boolean ssh) {
        if (base != null) return base.toString();
        return port == defaultPort(ssh) ? host : host + ":" + port;
    }
}
