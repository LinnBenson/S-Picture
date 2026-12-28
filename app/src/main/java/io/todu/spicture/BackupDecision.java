package io.todu.spicture;

/** 同一文件名下以字节数为基准。缺失必须由完整清单确认，未知大小不能当成缺失。 */
enum BackupDecision {
    KEEP, UPLOAD, DOWNLOAD, TRASH, DELETE_REMOTE, FORGET;

    static BackupDecision compare(Long previous, Long local, Long remote, boolean merge, boolean serverFirst) {
        if (local == null) {
            if (!merge) return KEEP;
            if (previous == null) return remote == null ? KEEP : DOWNLOAD;
            if (remote == null) return FORGET;
            return serverFirst && !remote.equals(previous) ? DOWNLOAD : DELETE_REMOTE;
        }
        if (remote == null) {
            if (!merge || previous == null) return UPLOAD;
            return local.equals(previous) || serverFirst ? TRASH : UPLOAD;
        }
        if (local.equals(remote)) return KEEP;
        if (previous != null) {
            if (previous.equals(remote)) return UPLOAD;
            if (previous.equals(local)) return merge ? DOWNLOAD : KEEP;
        }
        return serverFirst ? DOWNLOAD : UPLOAD;
    }
}
