package io.todu.spicture;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** 仅登记应用缓存目录里的临时文件。慢速写入不能仅凭修改时间判断是否已中断。 */
final class CacheParts {
    private static final Set<File> writing = new HashSet<>();
    private static final long MAX_IDLE = TimeUnit.HOURS.toMillis(1);

    static synchronized File create(String prefix, String suffix, File directory) throws IOException {
        File file = File.createTempFile(prefix, suffix + ".part", directory);
        writing.add(file);
        return file;
    }

    static synchronized void finish(File file) {
        if (file != null) {
            writing.remove(file);
            file.delete();
        }
    }

    static synchronized boolean remove(File file, boolean manual) {
        if (writing.contains(file)) return true;
        if (!manual && file.lastModified() >= System.currentTimeMillis() - MAX_IDLE) return true;
        return file.delete() || !file.exists();
    }
}
