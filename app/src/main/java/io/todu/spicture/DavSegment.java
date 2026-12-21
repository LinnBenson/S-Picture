package io.todu.spicture;

import java.io.*;

/** 限制分段边界，只有完整读完服务端声明的区间才能继续请求下一段。 */
final class DavSegment extends FilterInputStream {
    private long remaining;

    DavSegment(InputStream stream, long size) {
        super(stream);
        remaining = size;
    }

    long remaining() {
        return remaining;
    }

    boolean complete() {
        return remaining == 0;
    }

    @Override public int read() throws IOException {
        if (complete()) return -1;
        int value = in.read();
        if (value < 0) throw new EOFException();
        remaining--;
        return value;
    }

    @Override public int read(byte[] data, int offset, int size) throws IOException {
        if (size == 0) return 0;
        if (complete()) return -1;
        int count = in.read(data, offset, (int) Math.min(size, remaining));
        if (count < 0) throw new EOFException();
        remaining -= count;
        return count;
    }
}
