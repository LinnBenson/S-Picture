package io.todu.spicture;

import android.content.SharedPreferences;
import java.util.Arrays;

/** 保存实际并发数，0 表示自动。各协议的播放和传输设置互相独立。 */
enum NetworkConcurrency {
    SMB_PLAY("SMB 播放并发", Unit.SMB),
    SFTP_PLAY("SFTP 播放请求", Unit.REQUEST),
    DAV_PLAY("WebDAV 播放并发", Unit.DAV),
    SMB_UPLOAD("SMB 上传并发", Unit.SMB),
    SMB_DOWNLOAD("SMB 下载并发", Unit.SMB),
    SFTP_UPLOAD("SFTP 批量上传", Unit.FILES),
    SFTP_DOWNLOAD("SFTP 下载请求", Unit.REQUEST),
    DAV_DOWNLOAD("WebDAV 下载并发", Unit.DAV),
    BATCH("批量传输并发", Unit.FILES);

    static final int SMB_MAX = 16;
    static final int SMB_AUTO = 8;

    // 多文件平分单次任务的预算；低内存时不为手动高档额外分配缓冲。
    static int smbLanes(int setting, int files) {
        Runtime vm = Runtime.getRuntime();
        long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
        int limit = free < (24L << 20) ? 2 : free < (48L << 20) ? SMB_AUTO : SMB_MAX;
        return Math.max(1, Math.min(limit, setting == 0 ? SMB_AUTO : setting) / files);
    }

    private enum Unit {
        SMB(" 路", 0, 1, 2, 3, 4, 5, 6, 7, 8, 12, SMB_MAX),
        REQUEST(" 个", 0, 8, 16, 32, 48, 64),
        DAV(" 路", 0, 1, 2, 3, 4),
        FILES(" 个文件", 0, 1, 2, 3, 4);

        final String suffix;
        final int[] choices;

        Unit(String suffix, int... choices) {
            this.suffix = suffix;
            this.choices = choices;
        }
    }

    final String title;
    private final Unit unit;
    private final String key;

    NetworkConcurrency(String title, Unit unit) {
        this.title = title;
        this.unit = unit;
        key = "concurrency." + name();
    }

    String[] labels() {
        String[] labels = new String[unit.choices.length];
        labels[0] = "自动";
        for (int i = 1; i < labels.length; i++) labels[i] = unit.choices[i] + unit.suffix;
        return labels;
    }

    int index(SharedPreferences prefs) {
        return Math.max(0, Arrays.binarySearch(unit.choices, prefs.getInt(key, 0)));
    }

    int read(SharedPreferences prefs) {
        return unit.choices[index(prefs)];
    }

    void select(SharedPreferences prefs, int index) {
        prefs.edit().putInt(key, unit.choices[index]).apply();
    }

    // 一次传输共用一份快照，避免任务中途切换并发配置。
    record Transfer(int smbUpload, int smbDownload, int sftpUpload, int sftpDownload,
                    int davDownload, int batch) {
        Transfer(SharedPreferences prefs) {
            this(SMB_UPLOAD.read(prefs), SMB_DOWNLOAD.read(prefs), SFTP_UPLOAD.read(prefs),
                    SFTP_DOWNLOAD.read(prefs), DAV_DOWNLOAD.read(prefs), BATCH.read(prefs));
        }

        int files(boolean sftpTarget) {
            int count = batch == 0 ? 4 : batch;
            return sftpTarget && sftpUpload > 0 ? Math.min(count, sftpUpload) : count;
        }
    }
}
