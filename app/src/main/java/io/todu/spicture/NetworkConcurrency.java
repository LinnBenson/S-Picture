package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.SharedPreferences;
import java.util.Arrays;

/** 保存实际并发数，0 表示自动。各协议的播放和传输设置互相独立。 */
enum NetworkConcurrency {
    SMB_PLAY(R.string.ui_smb_playback_streams, Unit.SMB),
    SFTP_PLAY(R.string.ui_sftp_playback_requests, Unit.REQUEST),
    DAV_PLAY(R.string.ui_webdav_playback_streams, Unit.DAV),
    SMB_UPLOAD(R.string.ui_smb_upload_streams, Unit.SMB),
    SMB_DOWNLOAD(R.string.ui_smb_download_streams, Unit.SMB),
    SFTP_UPLOAD(R.string.ui_sftp_batch_uploads, Unit.FILES),
    SFTP_DOWNLOAD(R.string.ui_sftp_download_requests, Unit.REQUEST),
    DAV_DOWNLOAD(R.string.ui_webdav_download_streams, Unit.DAV),
    BATCH(R.string.ui_parallel_transfers, Unit.FILES);

    static final int SMB_MAX = 16;

    // 自动与手动共用并发上限，多文件平分通道，内存紧张时优先缩减缓冲。
    static int smbLanes(int setting, int files) {
        Runtime vm = Runtime.getRuntime();
        long free = vm.maxMemory() - vm.totalMemory() + vm.freeMemory();
        int limit = free < (24L << 20) ? 2 : free < (48L << 20) ? 8 : SMB_MAX;
        return Math.max(1, Math.min(limit, setting == 0 ? SMB_MAX : setting) / files);
    }

    private enum Unit {
        SMB(R.string.ui_streams, 0, 1, 2, 3, 4, 5, 6, 7, 8, 12, SMB_MAX),
        REQUEST(R.string.ui_requests, 0, 8, 16, 32, 48, 64),
        DAV(R.string.ui_streams, 0, 1, 2, 3, 4),
        FILES(R.string.ui_files, 0, 1, 2, 3, 4);

        final int suffix;
        final int[] choices;

        Unit(int suffix, int... choices) {
            this.suffix = suffix;
            this.choices = choices;
        }
    }

    final int title;
    private final Unit unit;
    private final String key;

    NetworkConcurrency(int title, Unit unit) {
        this.title = title;
        this.unit = unit;
        key = "concurrency." + name();
    }

    String[] labels() {
        String[] labels = new String[unit.choices.length];
        labels[0] = tr(R.string.ui_auto);
        for (int i = 1; i < labels.length; i++) labels[i] = unit.choices[i] + tr(unit.suffix);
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

        // 文件槽也占用通道。先分配可并行文件数，再由每个文件平分剩余预算。
        int files(Server server, boolean upload) {
            return files(server, upload, 0);
        }

        int files(Server server, boolean upload, long bytes) {
            if (server == null) return files(false);
            int count = files(upload && server.sftp());
            if (server.yieldBandwidth()) return 1;
            if (server.dav == null && !server.sftp())
                count = Math.min(count, smbLanes(upload ? smbUpload : smbDownload, 1));
            else if (server.dav != null && !upload && davDownload > 0)
                count = Math.min(count, davDownload);
            if (batch == 0 && !(upload && server.sftp() && sftpUpload > 0))
                count = Math.min(count, (upload ? server.uploadFiles : server.downloadFiles)
                        .files(bytes, upload && (server.sftp() || server.dav != null)).width());
            return count;
        }

        int files(boolean sftpTarget) {
            int count = batch == 0 ? 4 : batch;
            return sftpTarget && sftpUpload > 0 ? Math.min(count, sftpUpload) : count;
        }
    }
}
