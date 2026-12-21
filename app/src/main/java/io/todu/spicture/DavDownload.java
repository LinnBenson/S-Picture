package io.todu.spicture;

import java.io.*;

/** 大文件正常时复用整个响应。仅在服务端分段或中途断流时，凭强 ETag 从已交付位置续传。 */
final class DavDownload extends InputStream {
    private final WebDav dav;
    private final Media item;
    private final ReadCancellation signal;
    private InputStream response;
    private long position;
    private boolean retried;

    DavDownload(WebDav dav, Media item, ReadCancellation signal) {
        this.dav = dav;
        this.item = item;
        this.signal = signal;
    }

    @Override public int read(byte[] data, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (position == item.size) {
            // 未声明 Content-Length 的整流响应也要确认没有多余内容。
            if (response != null && response.read() != -1) throw new RemoteActions.Changed();
            return -1;
        }
        while (true) {
            if (signal.getAsBoolean()) throw new InterruptedIOException();
            if (response instanceof DavSegment part && part.complete()) close();
            if (response == null)
                response = dav.read(item.remote, position, item.size, signal, item.remoteTag);
            try {
                int n = response.read(data, offset, (int) Math.min(length, item.size - position));
                if (n <= 0) throw new EOFException();
                position += n;
                return n;
            } catch (IOException failure) {
                if (retried || position == 0 || signal.getAsBoolean()) throw failure;
                retried = true;
                close();
            }
        }
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
    }

    @Override public void close() throws IOException {
        if (response == null) return;
        try {
            response.close();
        } finally {
            signal.released();
            response = null;
        }
    }
}
