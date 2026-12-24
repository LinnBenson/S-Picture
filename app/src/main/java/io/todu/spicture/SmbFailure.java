package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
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
                                tr(R.string.ui_share_request_failed_try_server_share));
            }
            if (t instanceof jcifs.dcerpc.ndr.NdrException || t instanceof ProtocolException)
                return new SmbFailure("RPC_DATA", tr(R.string.ui_unexpected_share_list_response));
            if (t instanceof jcifs.smb.SmbUnsupportedOperationException)
                return new SmbFailure(
                        "UNSUPPORTED", root ? tr(R.string.ui_cannot_list_shares_try_server_share) : tr(R.string.ui_unsupported_smb_operation));
            if (t instanceof SecurityException) return new SmbFailure("SECURITY", tr(R.string.ui_network_request_denied_by_system));
            if (t instanceof UnknownHostException) return new SmbFailure("DNS", tr(R.string.ui_cannot_resolve_server_address));
            if (t instanceof NoRouteToHostException) return new SmbFailure("ROUTE", tr(R.string.ui_server_unreachable));
            if (t instanceof ConnectException) return new SmbFailure("CONNECT", tr(R.string.ui_connection_failed_check_address_and_port));
            if (t instanceof SocketTimeoutException
                    || t instanceof jcifs.util.transport.ConnectionTimeoutException
                    || t instanceof jcifs.util.transport.RequestTimeoutException)
                return new SmbFailure("TIMEOUT", tr(R.string.ui_server_timed_out));
            if (t instanceof SMBProtocolDowngradeException
                    || t instanceof SMBSignatureValidationException)
                return new SmbFailure("SIGNATURE", tr(R.string.ui_smb_protocol_or_signature_error));
            if (t instanceof jcifs.internal.SMBProtocolDecodingException)
                return new SmbFailure("PROTOCOL", tr(R.string.ui_cannot_read_smb_response_check_protocol));
            if (t instanceof SmbException smb) {
                int status = smb.getNtStatus();
                String code = String.format(java.util.Locale.ROOT, "0x%08X", status);
                String hint =
                        switch (status) {
                            case NT_STATUS_OBJECT_NAME_NOT_FOUND,
                                    NT_STATUS_OBJECT_PATH_NOT_FOUND,
                                    NT_STATUS_OBJECT_PATH_INVALID,
                                    NT_STATUS_NOT_FOUND ->
                                    tr(R.string.ui_share_directory_not_found_check_the);
                            case NT_STATUS_BAD_NETWORK_NAME -> tr(R.string.ui_share_not_found);
                            case NT_STATUS_ACCESS_DENIED, NT_STATUS_NETWORK_ACCESS_DENIED ->
                                    root ? tr(R.string.ui_shares_permission_denied) : tr(R.string.ui_access_denied_check_account_and_share);
                            case NT_STATUS_LOGON_FAILURE,
                                    NT_STATUS_WRONG_PASSWORD,
                                    NT_STATUS_NO_SUCH_USER ->
                                    tr(R.string.ui_sign_in_failed_check_account_domain);
                            case NT_STATUS_PASSWORD_EXPIRED, NT_STATUS_PASSWORD_MUST_CHANGE ->
                                    tr(R.string.ui_password_expired_or_needs_updating);
                            case NT_STATUS_ACCOUNT_LOCKED_OUT -> tr(R.string.ui_account_locked);
                            case NT_STATUS_CONNECTION_REFUSED -> tr(R.string.ui_connection_refused_check_the_port);
                            default -> null;
                        };
                if (hint != null) return new SmbFailure(code, hint);
                if (t instanceof SmbAuthException)
                    fallback = new SmbFailure("AUTH", tr(R.string.ui_sign_in_failed_check_account_domain));
                else if (status != NT_STATUS_UNSUCCESSFUL && status != 0 && fallback == null)
                    fallback = new SmbFailure(code, tr(R.string.ui_smb_server_error));
            }
            if ("This client is not compatible with the server.".equals(t.getMessage())
                    || "Server does not support SMB2".equals(t.getMessage()))
                return new SmbFailure("NEGOTIATE", tr(R.string.ui_negotiation_failed_check_smb_2_or));
            if (t instanceof java.io.EOFException || t instanceof SocketException)
                fallback = new SmbFailure("DISCONNECTED", tr(R.string.ui_connection_interrupted_incomplete_response));
        }
        if (fallback != null) return fallback;
        String category =
                error instanceof jcifs.CIFSException
                        ? "CIFS"
                        : error instanceof java.io.IOException ? "IO" : "CLIENT";
        return new SmbFailure(category, root ? tr(R.string.ui_cannot_list_shares_try_server_share) : tr(R.string.ui_smb_request_failed));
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
