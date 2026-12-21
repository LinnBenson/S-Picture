package io.todu.spicture;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** 布局只读媒体库的日期和尺寸，滚动时不查文件，也不改变媒体下标。 */
final class Timeline {
    static final int SPANS = 36;
    private static final DateTimeFormatter[] TITLES = {
        DateTimeFormatter.ofPattern("yyyy", Locale.CHINA),
        DateTimeFormatter.ofPattern("yyyy.MM", Locale.CHINA),
        DateTimeFormatter.ofPattern("yyyy.MM.dd", Locale.CHINA)
    };
    private static final DateTimeFormatter WEEKDAY =
            DateTimeFormatter.ofPattern("EEE", Locale.CHINA);

    interface Sink {
        void heading(int start, String title, String summary);

        void photo(int index, int span, float heightRatio, int rowSize);
    }

    static void layout(List<Media> photos, int level, int columns, Sink sink) {
        int start = 0;
        while (start < photos.size()) {
            LocalDate day = photos.get(start).day;
            int end = start + 1;
            while (end < photos.size() && same(day, photos.get(end).day, level)) end++;
            int count = end - start;
            String summary = (level == 2 ? WEEKDAY.format(day) + "  ·  " : "") + count + " 项";
            sink.heading(start, TITLES[level].format(day), summary);
            // 年视图只取最新一项，月视图填满一行，标题仍统计整组。
            int shown = switch (level) {
                case 0 -> 1;
                case 1 -> Math.min(count, columns);
                default -> count;
            };
            for (int i = start; i < start + shown; ) {
                int remaining = start + shown - i;
                // 均分剩余行，四张排成两行两张，避免最后一行只剩一个小格。
                int rows = (remaining + columns - 1) / columns;
                int n = (remaining + rows - 1) / rows;
                line(photos, i, n, sink);
                i += n;
            }
            start = end;
        }
    }

    private static boolean same(LocalDate a, LocalDate b, int level) {
        if (a.getYear() != b.getYear()) return false;
        if (level == 0) return true;
        return level == 1 ? a.getMonthValue() == b.getMonthValue() : a.equals(b);
    }

    private static float aspect(Media m) {
        if (m.width <= 0 || m.height <= 0) return 1;
        return (float) m.width / m.height;
    }

    private static float weight(Media m, int n) {
        float ratio = aspect(m);
        if (n == 1) return Math.max(1.2f, Math.min(2.45f, ratio));
        if (n == 2) return Math.max(.72f, Math.min(1.72f, ratio));
        return Math.max(.88f, Math.min(1.26f, ratio));
    }

    private static void line(List<Media> photos, int start, int n, Sink sink) {
        float sum = 0;
        for (int i = 0; i < n; i++) sum += weight(photos.get(start + i), n);
        int used = 0;
        float accumulated = 0;
        for (int i = 0; i < n; i++) {
            accumulated += weight(photos.get(start + i), n);
            int edge = i == n - 1 ? SPANS : Math.round(SPANS * accumulated / sum);
            if (n == 2 && i == 0) edge = Math.max(13, Math.min(23, edge));
            sink.photo(start + i, edge - used, 1f / sum, n);
            used = edge;
        }
    }

    static int height(float widthDp, float screenDp, float ratio, int count) {
        float cap = Math.min(count == 1 ? 300 : count == 2 ? 242 : 196, screenDp * .38f);
        return Math.round(Math.max(72, Math.min(widthDp * ratio, cap)));
    }
}
