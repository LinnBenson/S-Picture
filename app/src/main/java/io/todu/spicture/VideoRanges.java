package io.todu.spicture;

/** 取帧和播放共用有限的文件区段，保留文件头以减少二次打开时的读取。 */
final class VideoRanges {
    static final int BLOCK = 128 * 1024;
    private long fileSize;
    // 仅在此文件收到过有效的 HTTP 206 后，才允许从缓存末尾预热新的请求。
    volatile boolean davPartial;
    // 只记录播放读取的新数据，重复命中缓存不延长等待。
    volatile long lastRead;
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

    synchronized long indexOffset() {
        if (starts[0] != 0 || lengths[0] < 8) return 0;
        return VideoIndex.locate(java.nio.ByteBuffer.wrap(bytes[0], 0, lengths[0]), fileSize);
    }

    // 尾部已有连续缓存时，索引预取只补齐前面的缺口。
    synchronized long cachedTail(long end) {
        long before;
        do {
            before = end;
            for (int i = 0; i < lengths.length; i++) {
                if (starts[i] < end && starts[i] + lengths[i] >= end) end = starts[i];
            }
        } while (before != end);
        return end;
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

    // 较大的缓存多保留几页文件头和文件尾。索引与媒体帧共享原有容量上限。
    private int reservedPages() {
        if (bytes.length < 4 || fileSize < 2L * BLOCK) return 0;
        return (int) Math.min(bytes.length / 4, fileSize / (2L * BLOCK));
    }

    private int page(long position, int reserved) {
        if (reserved == 0 && position == 0) return 0;
        if (position < (long) reserved * BLOCK) {
            int slot = (int) (position / BLOCK);
            // 解析器跳到同页后半段时借用轮转页，保留已读的连续文件头。
            if (lengths[slot] == 0 || position <= starts[slot] + lengths[slot]) return slot;
        }
        if (reserved > 0 && position >= fileSize - (long) reserved * BLOCK)
            return bytes.length - 1 - (int) ((fileSize - position - 1) / BLOCK);
        if (last >= reserved && last < bytes.length - reserved && lengths[last] < BLOCK
                && starts[last] + lengths[last] == position) return last;
        rotating++;
        int first = reserved > 0 || bytes.length == 1 ? reserved : 1;
        if (rotating < first || rotating >= bytes.length - reserved) rotating = first;
        return rotating;
    }

    // 网络短读续写同一页，跨过文件尾索引边界时拆分，避免挤掉已缓存的文件头。
    synchronized void remember(long position, byte[] source, int count) {
        if (fileSize > 0) count = (int) Math.min(count, Math.max(0, fileSize - position));
        int reserved = reservedPages();
        int used = 0;
        while (used < count) {
            int slot = page(position, reserved);
            last = slot;
            if (bytes[slot] == null) bytes[slot] = new byte[BLOCK];
            if (starts[slot] + lengths[slot] != position || lengths[slot] == BLOCK) {
                starts[slot] = position;
                lengths[slot] = 0;
            }
            long boundary = Long.MAX_VALUE;
            if (slot < reserved) boundary = (slot + 1L) * BLOCK;
            else if (reserved > 0) boundary = fileSize - (long) Math.min(reserved, bytes.length - slot - 1) * BLOCK;
            int n = (int) Math.min(boundary - position, Math.min(count - used, BLOCK - lengths[slot]));
            System.arraycopy(source, used, bytes[slot], lengths[slot], n);
            lengths[slot] += n;
            position += n;
            used += n;
        }
    }

    // 离开播放页只留两端供再次打开，内存紧张时连同索引一起释放。
    synchronized void trim(boolean all) {
        for (int i = 0; i < bytes.length; i++) {
            if (!all && (i == 0 || i == bytes.length - 1)) continue;
            bytes[i] = null;
            lengths[i] = 0;
        }
        last = -1;
        rotating = 0;
    }
}
