package io.todu.spicture;

import java.io.*;
import java.util.function.BooleanSupplier;

/** 每个在途文件独占取消信号，不能关闭相册或其他文件正在使用的连接。 */
final class TransferRead {
    final ReadCancellation signal;
    private volatile SmbStartup parallel;

    TransferRead(BooleanSupplier stopped) {
        signal = new ReadCancellation(stopped);
    }

    void abort() {
        signal.abort();
        var active = parallel;
        if (active != null) active.stop();
    }

    InputStream open(Server server, Media item) throws Exception {
        if (server.dav != null && item.size >= (8L << 20) && WebDav.strong(item.remoteTag))
            return new DavDownload(server.dav, item, signal);
        // 多个 SMB 句柄必须指向同一版本。缺少修改时间时沿用单句柄读取。
        if (server.dav == null && !server.sftp() && item.size >= (8L << 20) && item.time > 0) {
            server.checkVersion(item);
            if (signal.getAsBoolean()) throw new InterruptedIOException();
            parallel = new SmbStartup(server, item, new VideoRanges(1), true, false);
        }
        var source = server.source(item.remote, item.size, signal).observe(item);
        source.transfer(parallel);
        return new FilterInputStream(source.input()) {
            // 双缓冲写完声明长度后再读一次文件尾，发布副本之前确认源版本。
            @Override public int read() throws IOException {
                int value = super.read();
                if (value < 0 && parallel != null) {
                    parallel.stop();
                    try {
                        server.checkVersion(item);
                    } catch (Exception changed) {
                        throw new IOException(changed);
                    }
                }
                return value;
            }

            @Override public void close() throws IOException {
                if (parallel != null) parallel.stop();
                source.close();
            }
        };
    }
}
