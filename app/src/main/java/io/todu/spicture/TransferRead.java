package io.todu.spicture;

import java.io.*;
import java.util.function.BooleanSupplier;

/** 每个在途文件独占取消信号，不能关闭相册或其他文件正在使用的连接。 */
final class TransferRead {
    final ReadCancellation signal;
    private final int width;
    private final NetworkConcurrency.Transfer limits;
    private volatile ReadCancellation verification;
    private volatile SmbStartup parallel;
    private volatile DavDownload download;

    TransferRead(BooleanSupplier stopped, int width, NetworkConcurrency.Transfer limits) {
        this.limits = limits;
        this.width = width;
        signal = new ReadCancellation(stopped);
    }

    void abort() {
        signal.abort();
        var check = verification;
        if (check != null) check.abort();
        var dav = download;
        if (dav != null) dav.abortAhead();
        var active = parallel;
        if (active != null) active.stop();
    }

    private void verify(Server server, Media item) throws Exception {
        // 文件尾校验时主文件句柄仍在使用，不能覆盖它的取消信号。
        if (verification == null) server.checkVersion(item);
        else server.checkVersion(item, verification);
    }

    InputStream open(Server server, Media item) throws Exception {
        return open(server, item, null);
    }

    InputStream open(Server server, Media item, BooleanSupplier primary) throws Exception {
        boolean large = item.size >= TransferPipe.PARALLEL_MIN;
        if (server.dav != null && large && WebDav.strong(item.remoteTag)) {
            download = new DavDownload(server.dav, item, signal, width == 1 ? limits.davDownload() : 1);
            download.primary = primary;
            return download;
        }
        // 多个 SMB 句柄必须指向同一版本。缺少修改时间时沿用单句柄读取。
        if (server.dav == null && !server.sftp() && large && item.time > 0) {
            if (primary != null) verification = new ReadCancellation(signal);
            verify(server, item);
            if (signal.getAsBoolean()) throw new InterruptedIOException();
            parallel = new SmbStartup(server, item, limits.smbDownload(), width);
            parallel.primary = primary;
        }
        var source = server.source(item.remote, item.size, signal).observe(item);
        source.transfer(parallel, limits.sftpDownload());
        return new FilterInputStream(source.input()) {
            private boolean checked;

            // 原图缓存按块读到 EOF，复制管线单独探测文件尾。两条路径都只复查一次版本。
            @Override public int read() throws IOException {
                return verifyEnd(super.read());
            }

            @Override public int read(byte[] data, int offset, int length) throws IOException {
                return verifyEnd(super.read(data, offset, length));
            }

            private int verifyEnd(int value) throws IOException {
                if (value < 0 && !checked && parallel != null) {
                    if (signal.getAsBoolean()) throw new InterruptedIOException();
                    parallel.stop();
                    try {
                        verify(server, item);
                        checked = true;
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
