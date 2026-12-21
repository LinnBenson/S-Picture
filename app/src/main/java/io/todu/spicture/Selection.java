package io.todu.spicture;

import java.util.*;

/** 保留选中顺序。选择模式即使减到零项也能继续选取或全选。 */
final class Selection {
    private final Set<Media> items = new LinkedHashSet<>();
    boolean active;

    void toggle(Media item) {
        active = true;
        if (!items.remove(item)) items.add(item);
    }

    boolean contains(Media item) {
        return items.contains(item);
    }

    int size() {
        return items.size();
    }

    List<Media> snapshot() {
        return List.copyOf(items);
    }

    void toggleAll(List<Media> visible) {
        boolean deselect = items.size() == visible.size();
        clear();
        active = true;
        if (!deselect) for (Media m : visible) toggle(m);
    }

    void clear() {
        items.clear();
        active = false;
    }
}
