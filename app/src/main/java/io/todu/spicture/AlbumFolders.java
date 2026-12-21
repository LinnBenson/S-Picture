package io.todu.spicture;

import android.os.Parcelable;

import java.util.ArrayDeque;
import java.util.List;

/** 只保存当前浏览路径上的列表和滚动位置。连接根路径始终由网络相册持有。 */
final class AlbumFolders {
    record Child(String path, String name, long time) {}

    private record Parent(String path, List<Child> children, List<Media> media, Parcelable position,
                          ScanDisplay.Position display) {}

    private final ArrayDeque<Parent> parents = new ArrayDeque<>();
    private String current;
    List<Child> children = List.of();

    boolean inside() {
        return current != null;
    }

    String path() {
        return current;
    }

    static String name(String directory) {
        int end = directory.length() - 1;
        return directory.substring(directory.lastIndexOf('/', end - 1) + 1, end);
    }

    void enter(Gallery gallery, String directory) {
        // 顶部返回时按最新封面重新分列，中途返回仍保留原来的阅读位置。
        Parcelable position = PhotoAnchor.atTop(gallery.grid) ? null
                : gallery.grid.getLayoutManager().onSaveInstanceState();
        parents.push(new Parent(current, children, gallery.albums.get(gallery.album),
                position, gallery.net.display.position()));
        current = directory;
        children = List.of();
    }

    void back(Gallery gallery) {
        Parent parent = parents.pop();
        current = parent.path();
        children = parent.children();
        gallery.albums.put(gallery.album, parent.media());
        gallery.net.display.restore(parent.display());
        gallery.renderFolder(parent.position());
    }

    void clear() {
        current = null;
        parents.clear();
        children = List.of();
    }
}
