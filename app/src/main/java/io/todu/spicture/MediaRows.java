package io.todu.spicture;

import java.util.AbstractList;
import java.util.RandomAccess;

/** 纯媒体瀑布流的行号就是媒体下标，只缓存最近访问的一小段，不为整个媒体库构造占位行。 */
final class MediaRows extends AbstractList<Tiles.Item> implements RandomAccess {
    private final Tiles.Item[] window = new Tiles.Item[128];
    private int count;

    MediaRows(int count) {
        this.count = count;
    }

    void resize(int count) {
        // 行只持有下标，增删照片后同一位置仍可复用。
        this.count = count;
    }

    @Override
    public int size() {
        return count;
    }

    @Override
    public Tiles.Item get(int position) {
        if (position < 0 || position >= count) throw new IndexOutOfBoundsException();
        int slot = position % window.length;
        Tiles.Item row = window[slot];
        if (row == null || row.index() != position) {
            row = new Tiles.Item(null, null, position);
            window[slot] = row;
        }
        return row;
    }
}
