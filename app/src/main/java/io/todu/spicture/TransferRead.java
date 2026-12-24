package io.todu.spicture;

import java.io.*;
import java.util.function.BooleanSupplier;

/** 每个在途文件独占取消信号，不能关闭相册或其他文件正在使用的连接。 */
final class TransferRead {
    final ReadCancellation signal;
    // 工作槽绑定独立的写入通道，与队列中的文件序号分开。
    final int worker;
    private final int width;
    private final NetworkConcurrency.Transfer limits;
    private volatile ReadCancellation verification;
    private volatile SmbStartup parallel;
    private volatile DavDownload download;

    TransferRead(BooleanSupplier stopped, int width, NetworkConcurrency.Transfer limits) {
        this(stopped, width, limits, 0);
    }

    TransferRead(BooleanSupplier stopped, int width, NetworkConcurrency.Transfer limits, int worker) {
        this.worker = worker;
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
        try {
            if (verification == null) server.checkVersion(item);
            else server.checkVersion(item, verification);
        } catch (Exception failure) {
            if (!signal.getAsBoolean()) server.transferFailed(failure);
            throw failure;
        }
    }

    InputStream open(Server server, Media item) throws Exception {
        return open(server, item, null);
    }

    InputStream open(Server server, Media item, BooleanSupplier primary) throws Exception {
        boolean yielding = server.yieldBandwidth();
        boolean large = item.size >= TransferPipe.PARALLEL_MIN;
        if (server.dav != null && large && WebDav.strong(item.remoteTag)) {
            int streams = limits.davDownload();
            // 两个大文件共享四路自动预算。小文件、手动多文件和后台让速仍沿用顺序读取。
            if (yielding) streams = 1;
            else if (width > 1) streams = width == 2 && streams == 0 && item.size >= (8L << 20) ? 2 : 1;
            download = new DavDownload(server, item, signal, streams);
            download.primary = primary;
            return download;
        }
        // 多个 SMB 句柄必须指向同一版本。缺少修改时间时沿用单句柄读取。
        if (server.dav == null && !server.sftp() && large && item.time > 0) {
            if (primary != null) verification = new ReadCancellation(signal);
            verify(server, item);
            if (signal.getAsBoolean()) throw new InterruptedIOException();
            parallel = new SmbStartup(server, item, limits.smbDownload(), yielding ? Math.max(width, 8) : width);
            parallel.primary = primary;
        }
        var source = server.source(item.remote, item.size, signal).observe(item);
        // 自动档按同批文件数共享请求预算，保留用户手动指定的队列深度。
        int requests = limits.sftpDownload();
        if (yielding) requests = 8;
        source.transfer(parallel, requests, width);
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
