package io.todu.spicture;

import java.util.List;

/** 收藏索引按时间降序维护，当前浏览列表可能使用用户选择的其他顺序。 */
final class Favorites {
    enum Result {
        KEEP,
        NEXT,
        EMPTY
    }

    static Result apply(
            Media item,
            boolean value,
            List<Media> favorites,
            List<Media> visible,
            int filteredIndex) {
        if (item.favorite == value) return Result.KEEP;
        item.favorite = value;
        if (value) {
            int index = 0;
            while (index < favorites.size() && favorites.get(index).time >= item.time) index++;
            favorites.add(index, item);
            return Result.KEEP;
        }
        favorites.remove(item);
        if (filteredIndex < 0) return Result.KEEP;
        visible.remove(filteredIndex);
        return visible.isEmpty() ? Result.EMPTY : Result.NEXT;
    }

    // 移除当前项后同一位置就是下一项，原本在末尾时改看上一项。
    static int nextIndex(int oldIndex, int size) {
        return Math.min(oldIndex, size - 1);
    }
}
