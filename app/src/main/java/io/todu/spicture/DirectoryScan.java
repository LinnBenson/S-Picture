package io.todu.spicture;

import java.util.*;

/** 按层扫描。后台读取目录，主线程按提交顺序合并结果，不受网络返回次序影响。 */
final class DirectoryScan {
    static String preference(String key) {
        return "subfolders:" + key;
    }

    record Page(List<Media> media, List<AlbumFolders.Child> children, int level) {}

    final String key, scope, data;
    final Server server;
    final int token;
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final Set<String> visited = new HashSet<>();
    final int depth;
    final String root;
    final long ticket = CacheCleanup.revision();
    final List<String> failed = new ArrayList<>();
    final Map<String, Media> previous = new HashMap<>();
    final List<Media> additions = new ArrayList<>();
    // 只登记已取得完整列表的目录，包括没有照片的空目录。
    final Set<String> listed = new HashSet<>();
    private final Set<String> seen = new HashSet<>();
    long lastAppend;
    DirectoryIndex.Snapshot cached, result;
    private List<AlbumFolders.Child> indexedFolders;
    boolean changed;
    private int headerChecks = 4;

    void restore(DirectoryIndex.Snapshot snapshot) {
        cached = snapshot;
        if (cached == null) return;
        indexedFolders = new ArrayList<>(cached.folders());
        remember(cached.items());
    }

    DirectoryIndex.Snapshot snapshot() {
        var folders = new ArrayList<>(boundary);
        AlbumOrder.sortFolders(folders);
        changed |= items.size() != previous.size() || !folders.equals(indexedFolders);
        var ordered = new ArrayList<>(items);
        ordered.sort(Comparator.comparingLong((Media item) -> item.time).reversed());
        return new DirectoryIndex.Snapshot(ordered, folders);
    }

    void remember(List<Media> displayed) {
        for (var item : displayed) previous.put(item.remote, item);
    }

    void retry(int index) {
        if (index < 0) {
            queue.addAll(failed);
            failed.clear();
        } else {
            queue.addLast(failed.remove(index));
        }
        incomplete = !failed.isEmpty();
        result = null;
    }

    final List<AlbumFolders.Child> boundary = new ArrayList<>();
    boolean reading, incomplete;
    final ArrayList<Media> items = new ArrayList<>();

    // 目录时间不能可靠反映文件内容变动，按路径和文件版本复用未变化的媒体对象。
    void collect(String directory, Page page) {
        if (page == null) {
            incomplete = true;
            failed.add(directory);
            return;
        }
        if (depth != ScanRange.ALL) listed.add(directory);
        for (var item : page.media()) {
            if (!seen.add(item.remote)) continue;
            Media old = previous.get(item.remote);
            if (old == null) additions.add(item);
            if (item != old) changed = true;
            items.add(item);
        }
        enqueue(page);
    }

    DirectoryScan(String key, String scope, String data, Server server, int token, String root, int depth) {
        this.key = key;
        this.scope = scope;
        this.data = data;
        this.server = server;
        this.token = token;
        this.root = root;
        this.depth = depth;
    }

    // 封面和目录列表使用同一份版本信息，确保缩略图缓存键一致。
    static Media media(String scope, String directory, Server.Entry entry) {
        String type = entry.mime();
        if (type == null) return null;
        var item = new Media(null, entry.name(), directory, type, entry.time(),
                entry.size(), 0, 0, false, false);
        item.remote = directory + entry.name();
        item.scope = scope;
        item.remoteTag = entry.tag();
        return item;
    }

    Page parse(String directory, List<Server.Entry> entries) {
        var items = new ArrayList<Media>();
        var children = new ArrayList<AlbumFolders.Child>();
        for (var entry : entries) {
            if (entry.directory()) {
                if (entry.name().equalsIgnoreCase("$RECYCLE.BIN")
                        || entry.name().equalsIgnoreCase("System Volume Information")) continue;
                if (server.canDescend(entry.name()))
                    children.add(new AlbumFolders.Child(directory + entry.name() + "/",
                            entry.name(), entry.time()));
                continue;
            }
            String remote = directory + entry.name();
            Media existing = previous.get(remote);
            byte[] replacement = null;
            if (existing != null && !existing.removed && existing.size == entry.size()
                    && existing.time == entry.time() && Objects.equals(existing.remoteTag, entry.tag())) {
                if (existing.sftpHeader != null && server.sftp() && headerChecks > 0) {
                    headerChecks--;
                    replacement = server.changedHeader(existing);
                }
                if (replacement == null) {
                    items.add(existing);
                    continue;
                }
                changed = true;
            }
            var item = media(scope, directory, entry);
            if (item == null) continue;
            if (replacement != null) {
                item.sftpHeader = replacement;
                item.modified = java.nio.ByteBuffer.wrap(replacement).getLong();
            }
            items.add(item);
        }
        // 目录路径均以斜杠结尾，只统计相册根路径之后的层级。
        int level = 0;
        for (int i = root.length(); i < directory.length(); i++)
            if (directory.charAt(i) == '/') level++;
        return new Page(items, children, level);
    }

    void enqueue(Page page) {
        if (depth != ScanRange.ALL && page.level() >= depth) {
            // 同名目录可能来自不同分支，显示相对路径便于区分。
            for (var child : page.children()) {
                if (page.level() == 0) {
                    boundary.add(child);
                    continue;
                }
                int end = child.path().length() - child.name().length() - 2;
                String parent = child.path().substring(root.length(), end);
                boundary.add(new AlbumFolders.Child(child.path(), child.name() + "\n" + parent, child.time()));
            }
            return;
        }
        for (var child : page.children())
            if (visited.add(child.path())) queue.addLast(child.path());
    }

    boolean hasNext() {
        return !queue.isEmpty();
    }

    String next() {
        reading = true;
        return queue.removeFirst();
    }
}
