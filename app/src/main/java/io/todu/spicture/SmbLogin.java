package io.todu.spicture;

import jcifs.smb.NtlmPasswordAuthenticator;

/** 使用分字段构造器，避免库再次把普通账号中的 @ 拆成域名。 */
final class SmbLogin extends NtlmPasswordAuthenticator {
    private SmbLogin(String domain, String user, String password) {
        super(null, domain, user, password);
    }

    static NtlmPasswordAuthenticator credentials(String user, String password, boolean literal) {
        // 旧配置和显式域账号保持原库解析顺序，不探测其他登录形式。
        if (!literal) return new NtlmPasswordAuthenticator("", user, password);
        int slash = user.indexOf('\\');
        if (slash > 0)
            return new SmbLogin(user.substring(0, slash), user.substring(slash + 1), password);
        return new SmbLogin("", user, password);
    }
}
