package io.todu.spicture;

import java.util.UUID;
import java.util.regex.Pattern;

/** 只处理本应用上传时生成的临时文件，其他隐藏文件仍由目录过滤器忽略。 */
final class BackupParts {
    private static final Pattern NAME = Pattern.compile(
            "\\.spicture-(?:([1-9][0-9]{12})-)?[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\.part");
    private final long cutoff = System.currentTimeMillis() - 86_400_000L;
    private final String root;
    private final BackupRun run;

    BackupParts(String root, BackupRun run) {
        this.root = root;
        this.run = run;
    }

    static String newName() {
        return ".spicture-" + System.currentTimeMillis() + "-" + UUID.randomUUID() + ".part";
    }

    // 恢复原件或服务端复制时，修改时间可能沿用照片原始日期。新文件还须核对上传开始时间。
    // 旧版只有随机编号，仍按服务器修改时间清理历史残留。
    static boolean expired(String name, long modified, long cutoff) {
        if (modified <= 0 || modified >= cutoff) return false;
        var match = NAME.matcher(name);
        if (!match.matches()) return false;
        String started = match.group(1);
        return started == null || Long.parseLong(started) < cutoff;
    }

    void clean(Server server, String path, Server.Entry entry) {
        if (entry.directory() || entry.size() < 0 || !expired(entry.name(), entry.time(), cutoff)
                || run.getAsBoolean()) return;
        var item = new Media(null, entry.name(), path, "application/octet-stream", entry.time(),
                entry.size(), 0, 0, false, false);
        item.remote = path + item.name;
        item.remoteTag = entry.tag();
        try {
            // 复用删除前的路径和版本核对，跳过列目录后又被写入的文件。
            server.deleteFile(item, root, true, false);
        } catch (Exception ignored) {
            // 权限不足或文件已变化时留到下轮，不能因此中断照片备份。
        }
    }
}
