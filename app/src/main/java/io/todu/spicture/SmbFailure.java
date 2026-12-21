package io.todu.spicture;

import static jcifs.smb.NtStatus.*;

import jcifs.smb.*;

import java.net.*;

/** 仅输出固定分类与协议状态码。异常文本可能包含服务器地址、用户和文件名。 */
record SmbFailure(String code, String hint) {
    static SmbFailure describe(Throwable error, boolean root) {
        SmbFailure fallback = null;
        if (error instanceof SmbShares.PipeFailure && error.getCause() != null)
            error = error.getCause();
        var visited =
                java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<Throwable, Boolean>());
        for (Throwable t = error; t != null && visited.add(t); t = t.getCause()) {
            if (t instanceof jcifs.dcerpc.DcerpcException rpc) {
                int status = rpc.getErrorCode();
                fallback =
                        new SmbFailure(
                                status == 0
                                        ? "RPC"
                                        : String.format(
                                                java.util.Locale.ROOT, "RPC_0x%08X", status),
                                "共享服务请求失败，可直接填写 服务器/共享名");
            }
            if (t instanceof jcifs.dcerpc.ndr.NdrException || t instanceof ProtocolException)
                return new SmbFailure("RPC_DATA", "共享列表响应格式异常");
            if (t instanceof jcifs.smb.SmbUnsupportedOperationException)
                return new SmbFailure(
                        "UNSUPPORTED", root ? "不支持共享枚举，可直接填写 服务器/共享名" : "当前 SMB 操作不受支持");
            if (t instanceof SecurityException) return new SmbFailure("SECURITY", "系统拒绝了网络请求");
            if (t instanceof UnknownHostException) return new SmbFailure("DNS", "无法解析服务器地址");
            if (t instanceof NoRouteToHostException) return new SmbFailure("ROUTE", "无法到达服务器网络");
            if (t instanceof ConnectException) return new SmbFailure("CONNECT", "连接失败，请检查地址和端口");
            if (t instanceof SocketTimeoutException
                    || t instanceof jcifs.util.transport.ConnectionTimeoutException
                    || t instanceof jcifs.util.transport.RequestTimeoutException)
                return new SmbFailure("TIMEOUT", "等待服务器响应超时");
            if (t instanceof SMBProtocolDowngradeException
                    || t instanceof SMBSignatureValidationException)
                return new SmbFailure("SIGNATURE", "SMB 协议或签名校验失败");
            if (t instanceof jcifs.internal.SMBProtocolDecodingException)
                return new SmbFailure("PROTOCOL", "无法解析 SMB 响应，请检查协议和端口");
            if (t instanceof SmbException smb) {
                int status = smb.getNtStatus();
                String code = String.format(java.util.Locale.ROOT, "0x%08X", status);
                String hint =
                        switch (status) {
                            case NT_STATUS_OBJECT_NAME_NOT_FOUND,
                                    NT_STATUS_OBJECT_PATH_NOT_FOUND,
                                    NT_STATUS_OBJECT_PATH_INVALID,
                                    NT_STATUS_NOT_FOUND ->
                                    "找不到共享目录，请检查路径";
                            case NT_STATUS_BAD_NETWORK_NAME -> "找不到指定的共享名";
                            case NT_STATUS_ACCESS_DENIED, NT_STATUS_NETWORK_ACCESS_DENIED ->
                                    root ? "无权枚举共享，可直接填写 服务器/共享名" : "访问被拒绝，请检查账号和共享权限";
                            case NT_STATUS_LOGON_FAILURE,
                                    NT_STATUS_WRONG_PASSWORD,
                                    NT_STATUS_NO_SUCH_USER ->
                                    "身份验证失败，请检查用户名、域和密码";
                            case NT_STATUS_PASSWORD_EXPIRED, NT_STATUS_PASSWORD_MUST_CHANGE ->
                                    "账号密码已过期或需要更新";
                            case NT_STATUS_ACCOUNT_LOCKED_OUT -> "账号已锁定";
                            case NT_STATUS_CONNECTION_REFUSED -> "服务器拒绝连接，请检查端口";
                            default -> null;
                        };
                if (hint != null) return new SmbFailure(code, hint);
                if (t instanceof SmbAuthException)
                    fallback = new SmbFailure("AUTH", "身份验证失败，请检查用户名、域和密码");
                else if (status != NT_STATUS_UNSUCCESSFUL && status != 0 && fallback == null)
                    fallback = new SmbFailure(code, "服务器返回 SMB 错误");
            }
            if ("This client is not compatible with the server.".equals(t.getMessage())
                    || "Server does not support SMB2".equals(t.getMessage()))
                return new SmbFailure("NEGOTIATE", "SMB 协商失败，请核对 SMB 2/3 兼容性");
            if (t instanceof java.io.EOFException || t instanceof SocketException)
                fallback = new SmbFailure("DISCONNECTED", "连接中断，未收到完整响应");
        }
        if (fallback != null) return fallback;
        String category =
                error instanceof jcifs.CIFSException
                        ? "CIFS"
                        : error instanceof java.io.IOException ? "IO" : "CLIENT";
        return new SmbFailure(category, root ? "未能列出共享，可尝试填写 服务器/共享名" : "未能完成 SMB 请求");
    }

    // 只保留已知库及系统异常类型，绝不输出异常消息、地址、路径和凭据。
    static String chain(Throwable error) {
        var names = new java.util.StringJoiner(" → ");
        var seen =
                java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<Throwable, Boolean>());
        for (Throwable t = error; t != null && seen.size() < 8 && seen.add(t); t = t.getCause()) {
            String type = t.getClass().getName();
            if (t instanceof SmbShares.PipeFailure) continue;
            names.add(
                    type.startsWith("jcifs.") || type.startsWith("java.")
                            ? t.getClass().getSimpleName()
                            : "App");
        }
        return names.toString();
    }

    String summary(String operation) {
        return "SMB · " + operation + " · " + code;
    }
}
