package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.SharedPreferences;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;
import java.util.concurrent.TimeUnit;

/** 同一备份目标共用一次连接退避。独立保存当前故障，不挤掉文件传输和恢复的未读消息。 */
final class BackupRetry {
    static final String COUNT = "backupRetryCount", NOTICE = "backupRetryNotice", UNREAD = "backupRetryUnread";
    private static final String UNTIL = "backupRetryUntil", SESSION = "backupRetrySession";
    private static final String REASON = "backupRetryReason";
    private static final long HOUR = TimeUnit.HOURS.toMillis(1);

    record Problem(String hint, boolean temporary) {}

    // 只使用固定提示，禁止将地址、账号和底层异常文本写进消息记录。
    static Problem describe(Exception error) {
        for (Throwable e = error; e != null; e = e.getCause()) {
            if (e instanceof BackupTarget.LoginRequired)
                return new Problem(tr(R.string.ui_check_the_destination_and_save_your), false);
            if (e instanceof WebDav.Failure f) {
                if (f.status == 404) return missing();
                if (f.status == 403) return denied();
                return new Problem(f.getMessage(), f.status == 408 || f.status == 429
                        || f.status >= 500 && f.status != 507);
            }
            if (e instanceof SftpException s) {
                if (s.id == 2) return missing();
                if (s.id == 3) return denied();
                if (s.id == 6 || s.id == 7) return new Problem(tr(R.string.ui_cannot_connect_to_server), true);
            }
            if (e instanceof JSchException) {
                String message = String.valueOf(e.getMessage());
                if (message.startsWith("Auth ")) return new Problem(tr(R.string.ui_sign_in_failed_check_your_account), false);
                if (message.contains("HostKey") || message.contains("host key"))
                    return new Problem(tr(R.string.retry_fingerprint), false);
            }
            if (e instanceof javax.net.ssl.SSLException)
                return new Problem(tr(R.string.ui_https_verification_failed_check_the_certificate), false);
            if (e instanceof SecurityException || e instanceof java.nio.file.AccessDeniedException) return denied();
            if (e instanceof jcifs.CIFSException)
                return new Problem(SmbFailure.describe(e, false).hint(), AddressRoutes.unreachable(error));
        }
        if (AddressRoutes.unreachable(error)) {
            var reason = SmbFailure.describe(error, false);
            String hint = switch (reason.code()) {
                case "DNS", "TIMEOUT", "CONNECT", "ROUTE", "DISCONNECTED" -> reason.hint();
                default -> tr(R.string.ui_cannot_connect_to_server);
            };
            return new Problem(hint, true);
        }
        return new Problem(tr(R.string.ui_cannot_read_backup_folder_try_again), false);
    }

    private static Problem missing() {
        return new Problem(tr(R.string.retry_missing), false);
    }

    private static Problem denied() {
        return new Problem(tr(R.string.retry_denied), false);
    }

    static long delay(int count, boolean temporary) {
        if (!temporary || count >= 4) return HOUR;
        return TimeUnit.MINUTES.toMillis(count == 1 ? 5 : count == 2 ? 15 : 30);
    }

    static long remaining(SharedPreferences prefs) {
        long left = prefs.getLong(UNTIL, 0) - System.currentTimeMillis();
        // 用户调慢系统时钟时，旧时间不能让重试无限期推迟。
        return left > HOUR ? 0 : Math.max(0, left);
    }

    static boolean explicit(SharedPreferences prefs) {
        return !prefs.contains(UNTIL);
    }

    static void now(SharedPreferences prefs) {
        if (prefs.contains(UNTIL)) prefs.edit().remove(UNTIL).apply();
    }

    static void clear(SharedPreferences prefs) {
        if (prefs.contains(COUNT)) prefs.edit().remove(COUNT).remove(UNTIL).remove(SESSION)
                .remove(REASON).remove(NOTICE).remove(UNREAD).apply();
    }

    static void checkTarget(SharedPreferences prefs) {
        if (!prefs.contains(COUNT)) return;
        boolean changed = !prefs.getString(Backup.SESSION, "").equals(prefs.getString(SESSION, ""));
        boolean disabled = !Backup.enabled(prefs) && !prefs.getBoolean(Backup.PAUSE, false);
        if (changed || disabled || !prefs.contains(Backup.TARGET)) clear(prefs);
    }

    // 只在任务仍有效时由主线程登记一次。读过提醒后，同一故障只更新次数。
    static void failed(SharedPreferences prefs, Problem problem, boolean manual) {
        int count = prefs.getInt(COUNT, 0) + 1;
        boolean notified = prefs.contains(NOTICE);
        boolean visible = manual || !problem.temporary || count >= 3 || notified;
        var edit = prefs.edit().putString(SESSION, prefs.getString(Backup.SESSION, ""))
                .putInt(COUNT, count).putLong(UNTIL, System.currentTimeMillis() + delay(count, problem.temporary));
        if (visible) {
            String message = problem.hint;
            if (count > 1) message += " · " + tr(R.string.retry_count, count);
            edit.putString(NOTICE, Backup.timestamp() + message);
            if (manual || !notified || !problem.temporary && !problem.hint.equals(prefs.getString(REASON, "")))
                edit.putBoolean(UNREAD, true);
        }
        edit.putString(REASON, problem.hint).apply();
    }
}
