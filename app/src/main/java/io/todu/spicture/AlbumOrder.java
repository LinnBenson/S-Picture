package io.todu.spicture;

import java.text.Collator;
import java.util.*;

/** 相册和相册内的排序分别保存。旧的数量排序改用最近更新时间。 */
enum AlbumOrder {
    NEWEST(R.string.ui_date, false, R.drawable.ic_time_down),
    OLDEST(R.string.ui_date, true, R.drawable.ic_time_up),
    NAME_ASC(R.string.ui_file_name, true, R.drawable.ic_name_up),
    NAME_DESC(R.string.ui_file_name, false, R.drawable.ic_name_down),
    MANUAL(R.string.ui_manual_order, false, R.drawable.ic_drag);

    private static final int MANUAL_VALUE = 3;
    final int title;
    final boolean ascending;
    final int icon;

    AlbumOrder(int title, boolean ascending, int icon) {
        this.title = title;
        this.ascending = ascending;
        this.icon = icon;
    }

    private static String key(Gallery g, String album) {
        if (album != null) return "mediaOrder:" + album;
        return g.inMore ? "moreAlbumOrder" : "albumOrder";
    }

    static AlbumOrder current(Gallery g, String album) {
        int value = g.prefs.getInt(key(g, album), album == null ? MANUAL_VALUE : 0);
        if (album == null) {
            return switch (value) {
                case 1 -> NAME_ASC;
                case MANUAL_VALUE -> MANUAL;
                case 4 -> OLDEST;
                case 5 -> NAME_DESC;
                default -> NEWEST;
            };
        }
        return switch (value) {
            case 1 -> OLDEST;
            case 2 -> NAME_ASC;
            case 3 -> NAME_DESC;
            default -> NEWEST;
        };
    }

    void apply(Gallery g, String album) {
        if (this == MANUAL) AlbumDrag.rememberInitial(g);
        if (album != null && album.startsWith("net:")) g.net.display.sort();
        int value = switch (this) {
            case NEWEST -> 0;
            case OLDEST -> album == null ? 4 : 1;
            case NAME_ASC -> album == null ? 1 : 2;
            case NAME_DESC -> album == null ? 5 : 3;
            case MANUAL -> MANUAL_VALUE;
        };
        g.prefs.edit().putInt(key(g, album), value).apply();
        g.render();
        if (g.grid != null) g.grid.scrollToPosition(0);
    }

    // 缺少时间的网络相册放在末尾，排序不触发网络连接。
    static long latest(Gallery g, String key) {
        if (key.startsWith("net:")) return g.prefs.getLong("latest:" + key, 0);
        var items = g.albums.get(key);
        return items == null || items.isEmpty() ? 0 : items.get(0).time;
    }

    private <T> Comparator<T> comparator(java.util.function.Function<T, String> label,
            java.util.function.ToLongFunction<T> time) {
        Comparator<T> name = Comparator.comparing(label, Collator.getInstance(Locale.CHINA));
        if (this == NAME_ASC || this == NAME_DESC) {
            // 文件名索引与排序共用首字母分组，数字和其他文字归入 #。
            Comparator<T> grouped = Comparator.<T>comparingInt(item ->
                    letter(label.apply(item))).thenComparing(name);
            return ascending ? grouped : grouped.reversed();
        }
        Comparator<T> date = Comparator.comparingLong(time);
        if (this == OLDEST)
            date = Comparator.comparingLong(item -> {
                long value = time.applyAsLong(item);
                return value <= 0 ? Long.MAX_VALUE : value;
            });
        else date = date.reversed();
        return date.thenComparing(name);
    }

    static int letter(String name) {
        if (name.isEmpty()) return 0;
        char c = Character.toUpperCase(name.charAt(0));
        return c >= 'A' && c <= 'Z' ? c - 'A' + 1 : 0;
    }

    record Albums(List<String> keys, int hiddenCount) {}

    static Albums keys(Gallery g, boolean hidden) {
        List<String> keys = new ArrayList<>();
        int hiddenCount = 0;
        // 相册页按展示名检索，包含移入“更多”的本机和网络相册，不查询内部文件。
        boolean includeMore = !hidden && g.search.filtering();
        for (String key : g.albums.keySet()) {
            if (key.startsWith("net:") || !key.contains("/")) continue;
            boolean excluded = g.hidden(key);
            if (excluded) hiddenCount++;
            if (includeMore || excluded == hidden) keys.add(key);
        }
        // 网络相册按已保存的配置分组，无需连接服务器或加载封面。
        for (String key : g.prefs.getAll().keySet()) {
            if (!key.startsWith("net:")) continue;
            boolean excluded = g.hidden(key);
            if (excluded) hiddenCount++;
            if (includeMore || excluded == hidden) keys.add(key);
        }
        var order = current(g, null).comparator(g::title, k -> latest(g, k));
        keys.sort(order.thenComparing(Comparator.naturalOrder()));
        return new Albums(keys, hiddenCount);
    }

    List<Media> forDisplay(List<Media> newest) {
        if (this == NEWEST) return newest;
        var result = new ArrayList<>(newest);
        result.sort(comparator((Media m) -> m.name, m -> m.time).thenComparing(m -> m.remote));
        return result;
    }

    static void sortMedia(Gallery g, List<Media> items) {
        if (g.album.startsWith("net:") && g.net.display.fixed()) return;
        AlbumOrder order = current(g, g.album);
        // 媒体库与网络扫描结果已按最新在前排列，默认规则不重复排序。
        if (order != NEWEST || g.album.startsWith("net:") && g.net.scanning())
            items.sort(order.comparator((Media m) -> m.name, m -> m.time));
    }

    // 子目录固定按名称升序，同名目录再按路径排序，不跟随相册中的媒体排序。
    static void sortFolders(List<AlbumFolders.Child> folders) {
        if (folders.size() < 2) return;
        folders.sort(NAME_ASC.comparator(AlbumFolders.Child::name, AlbumFolders.Child::time)
                .thenComparing(AlbumFolders.Child::path));
    }
}
