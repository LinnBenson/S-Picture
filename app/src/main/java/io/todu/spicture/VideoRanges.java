package io.todu.spicture;

/** 取帧和播放共用有限的文件区段，保留文件头以减少二次打开时的读取。 */
final class VideoRanges {
    static final int BLOCK = 128 * 1024;
    private long fileSize;
    // 仅在此文件收到过有效的 HTTP 206 后，才允许从缓存末尾预热新的请求。
    volatile boolean davPartial;
    private int rotating;
    private final byte[][] bytes;

    VideoRanges(long length) {
        this();
        fileSize = length;
    }
    private final long[] starts;
    private final int[] lengths;

    VideoRanges() {
        this(capacity());
    }

    private static int capacity() {
        Runtime vm = Runtime.getRuntime();
        long free = (vm.maxMemory() - vm.totalMemory() + vm.freeMemory()) >> 20;
        return free < 48 ? 4 : free >= 160 ? 16 : 8;
    }

    VideoRanges(int count) {
        bytes = new byte[count][];
        starts = new long[count];
        lengths = new int[count];
    }
    private int last = -1;

    // 跳过取帧阶段已缓存的连续区段，避免两个句柄从同一偏移开始读。
    synchronized long afterCached(long position) {
        long before;
        do {
            before = position;
            for (int i = 0; i < lengths.length; i++) {
                if (position >= starts[i] && position - starts[i] < lengths[i])
                    position = starts[i] + lengths[i];
            }
        } while (before != position);
        return position;
    }

    synchronized boolean contains(long position) {
        for (int i = 0; i < lengths.length; i++)
            if (position >= starts[i] && position - starts[i] < lengths[i]) return true;
        return false;
    }

    // 缓存命中不改动底层网络流的位置，后续顺序读取可以沿用原连接。
    synchronized int copy(long position, byte[] target, int offset, int count) {
        for (int i = 0; i < bytes.length; i++) {
            long delta = position - starts[i];
            if (delta < 0 || delta >= lengths[i]) continue;
            int n = Math.min(count, lengths[i] - (int) delta);
            System.arraycopy(bytes[i], (int) delta, target, offset, n);
            return n;
        }
        return 0;
    }

    // 短读合并到连续页。跨页时填满当前页，再写下一页，保留完整的头部和尾部。
    synchronized void remember(long position, byte[] source, int count) {
        int tail = fileSize > BLOCK && bytes.length >= 4 ? bytes.length - 1 : bytes.length;
        int used = 0;
        while (used < count) {
            boolean atTail = tail < bytes.length && position >= fileSize - BLOCK && position >= BLOCK;
            if (last < 0 || starts[last] + lengths[last] != position || lengths[last] == BLOCK
                    || (atTail && last != tail)) {
                if (position == 0) last = 0;
                else if (atTail) last = tail;
                else {
                    rotating = rotating + 1 >= tail ? 1 : rotating + 1;
                    last = rotating;
                }
                if (bytes[last] == null) bytes[last] = new byte[BLOCK];
                starts[last] = position;
                lengths[last] = 0;
            }
            int n = Math.min(count - used, BLOCK - lengths[last]);
            if (tail < bytes.length && position < fileSize - BLOCK && fileSize >= 2L * BLOCK)
                n = (int) Math.min(n, fileSize - BLOCK - position);
            System.arraycopy(source, used, bytes[last], lengths[last], n);
            lengths[last] += n;
            position += n;
            used += n;
        }
    }
}
