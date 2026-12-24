package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

/** 将服务器和共享目录分开保存。直接指定共享可跳过服务器根目录枚举。 */
record SmbAddress(Endpoint endpoint, String path) {
    static SmbAddress parse(String address, String port) {
        String value = address.trim().replace('\\', '/');
        if (value.regionMatches(true, 0, "smb://", 0, 6)) value = value.substring(6);
        else if (value.startsWith("//")) value = value.substring(2);
        int slash = value.indexOf('/');
        String host = slash < 0 ? value : value.substring(0, slash);
        var endpoint = Endpoint.parse(host, port, false);
        if (slash < 0) return new SmbAddress(endpoint, "/");
        StringBuilder dir = new StringBuilder("/");
        for (String part : value.substring(slash + 1).split("/")) {
            if (part.isEmpty()) continue;
            if (part.equals(".")
                    || part.equals("..")
                    || part.indexOf('?') >= 0
                    || part.indexOf(':') >= 0) throw new IllegalArgumentException(tr(R.string.ui_check_the_share_path));
            dir.append(part).append('/');
        }
        return new SmbAddress(endpoint, dir.toString());
    }
}
