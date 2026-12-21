package io.todu.spicture;

/** 取帧和播放共用有限的文件区段，保留文件头以减少二次打开时的读取。 */
final class VideoRanges {
    static final int BLOCK = 128 * 1024;
    private long fileSize;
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

    // 合并 SFTP 短读。首个区段留给文件头，其余区段按写入顺序循环使用。
    synchronized void remember(long position, byte[] source, int count) {
        if (last < 0 || starts[last] + lengths[last] != position || lengths[last] + count > BLOCK) {
            // 头部和尾部索引分别留一个位置，顺序播放只轮换中间的缓存。
            int end = fileSize > BLOCK && bytes.length >= 4 ? bytes.length - 1 : bytes.length;
            if (position == 0) last = 0;
            else if (end < bytes.length && position >= fileSize - BLOCK) last = end;
            else {
                rotating = rotating + 1 >= end ? 1 : rotating + 1;
                last = rotating;
            }
            if (bytes[last] == null) bytes[last] = new byte[BLOCK];
            starts[last] = position;
            lengths[last] = 0;
        }
        System.arraycopy(source, 0, bytes[last], lengths[last], count);
        lengths[last] += count;
    }
}
