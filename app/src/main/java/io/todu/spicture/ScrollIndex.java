package io.todu.spicture;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;

/** 使用适配器行号定位，时间线标题、折叠的年月分组和子目录都占用真实位置。 */
final class ScrollIndex {
    private final Tiles tiles;
    private final List<Media> photos;
    private final boolean reversed;
    private final int[] starts = new int[27];
    private final int[] ends = new int[27];
    final boolean names, yearsOnly;
    private int indexed = -1;
    private int groups;

    ScrollIndex(Tiles tiles) {
        this.tiles = tiles;
        photos = tiles.g.photos;
        yearsOnly = tiles.timeline && tiles.g.level == 0 && !tiles.g.selection.active;
        var order = tiles.g.tab ? AlbumOrder.current(tiles.g, tiles.g.album) : AlbumOrder.NEWEST;
        if (tiles.water && photos.isEmpty() && !tiles.rows.isEmpty()) order = AlbumOrder.NAME_ASC;
        reversed = order == AlbumOrder.NAME_DESC;
        names = reversed || order == AlbumOrder.NAME_ASC;
    }

    void invalidate() {
        indexed = -1;
    }

    int size() {
        return tiles.albums ? tiles.movableCount : tiles.rows.size();
    }

    int month(int row) {
        if (tiles.rows instanceof MediaRows) {
            var media = photos.get(row);
            return media.time <= 0 ? 0 : media.day.getYear() * 100 + media.day.getMonthValue();
        }
        var item = tiles.rows.get(row);
        LocalDate day;
        if (item.index() >= 0 && item.index() < photos.size()) {
            var media = photos.get(item.index());
            if (media.time <= 0) return 0;
            day = media.day;
        } else {
            long time = 0;
            if (tiles.albums) time = AlbumOrder.latest(tiles.g, item.key());
            else {
                int folder = tiles.g.net.display.foldersLast ? row - photos.size() : row;
                if (folder >= 0 && folder < tiles.g.net.folders.children.size())
                    time = tiles.g.net.folders.children.get(folder).time();
            }
            if (time <= 0) return 0;
            day = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate();
        }
        return day.getYear() * 100 + day.getMonthValue();
    }

    int letter(int row) {
        var item = tiles.rows.get(row);
        String text = item.index() >= 0 && item.index() < photos.size()
                ? photos.get(item.index()).name : item.text();
        return AlbumOrder.letter(text == null ? "" : text);
    }

    int slot(int letter) {
        return reversed ? 26 - letter : letter;
    }

    // 只在文件名模式首次滑动时建立索引，扫描追加或收藏移除后再更新。
    void prepare() {
        if (!names || indexed == size()) return;
        groups = 0;
        Arrays.fill(starts, -1);
        Arrays.fill(ends, -1);
        for (int i = 0; i < size(); i++) {
            int group;
            if (tiles.rows instanceof MediaRows) {
                // 全量构建字母索引时直接读文件名，不冲掉屏内行缓存。
                group = slot(AlbumOrder.letter(photos.get(i).name));
            } else {
                var item = tiles.rows.get(i);
                if (tiles.albums && "收藏".equals(item.key())) continue;
                if (!tiles.albums && !photos.isEmpty() && item.index() < 0) continue;
                group = slot(letter(i));
            }
            if (starts[group] < 0) {
                starts[group] = i;
                groups++;
            }
            ends[group] = i;
        }
        indexed = size();
    }

    boolean available(int slot) {
        return starts[slot] >= 0;
    }

    float fraction(int row) {
        if (!names || groups < 2) return (float) row / (size() - 1);
        return slot(letter(row)) / 26f;
    }

    int target(float fraction) {
        int last = size() - 1;
        // 相机照片常全部以 IMG 开头，此时让整条轨道都能用来定位。
        if (!names || groups < 2) return Math.round(fraction * last);
        float value = fraction * 26;
        int group = Math.round(value);
        if (available(group)) return starts[group];
        int before = group - 1, after = group + 1;
        while (before >= 0 && !available(before)) before--;
        while (after < 27 && !available(after)) after++;
        if (before < 0) return starts[after];
        if (after == 27) return ends[before];
        return value - before <= after - value ? ends[before] : starts[after];
    }
}
