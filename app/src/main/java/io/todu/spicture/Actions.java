package io.todu.spicture;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.widget.*;

import java.io.*;
import java.util.*;

final class Actions {
    final Gallery g;
    final Media m;
    final ContentResolver resolver;

    Actions(Gallery g, Media m) {
        this.g = g;
        this.m = m;
        resolver = g.getContentResolver();
    }

    void detail(LinearLayout body, int id, String value) {
        LinearLayout row = g.box(false);
        ImageView symbol = new ImageView(g);
        g.icon(symbol, id);
        g.tint(symbol, Screen.MUTED);
        g.pad(symbol, 6, 6);
        row.addView(symbol, g.dp(32), g.dp(32));
        var text = g.label(value, 14, false);
        text.setTextColor(Screen.MUTED);
        g.pad(text, 5, 4);
        row.addView(text);
        body.addView(row, -1, -2);
    }

    void details(LinearLayout body, Viewer viewer) {
        var facts = SheetMenu.group(g, body);
        g.pad(facts, 12, 10);
        var filename = g.label(m.name, Screen.BODY, true);
        filename.setMaxLines(2);
        g.pad(filename, 6, 4);
        filename.setEllipsize(android.text.TextUtils.TruncateAt.END);
        facts.addView(filename);
        if (m.video() && m.vault == null) {
            detail(facts, R.drawable.ic_date, android.text.format.DateFormat
                    .format("yyyy.MM.dd · HH:mm:ss", m.time).toString());
        } else viewer.details.load(viewer, this, facts);
        g.divider(facts, 6);
        String size = android.text.format.Formatter.formatFileSize(g, m.size);
        String format = m.mime.substring(m.mime.lastIndexOf('/') + 1).toUpperCase(Locale.ROOT);
        if (m.live()) format += m.pairedVideo == null ? " + MP4" : " + MOV";
        detail(facts, R.drawable.ic_file, format + "  ·  " + size);
        if (m.width > 0) detail(facts, R.drawable.ic_size, m.width + " × " + m.height);
        detail(facts, R.drawable.ic_folder, m.vault == null ? m.path : m.vault.path());
    }

    void menu() {
        if (m.vault != null && !g.security.enabled()) return;
        var dialog = g.sheet();
        var body = g.sheetBody(dialog, m.name);
        if (m.vault != null) {
            menuRow(dialog, SheetMenu.group(g, body), 9, "解密并还原", R.drawable.ic_restore);
            menuRow(dialog, SheetMenu.group(g, body), 7, "彻底删除", R.drawable.ic_trash);
        } else if (m.trash && m.remote == null) {
            menuRow(dialog, SheetMenu.group(g, body), 6, "恢复", R.drawable.ic_restore);
            menuRow(dialog, SheetMenu.group(g, body), 7, "彻底删除", R.drawable.ic_trash);
        } else {
            var quick = new SheetMenu.Shortcuts(g);
            quick.add("分享", g.menuDrawable(R.drawable.ic_share), () -> select(dialog, 0));
            if (m.remote == null) {
                var heart = g.menuDrawable(m.favorite ? R.drawable.ic_favorite : R.drawable.ic_heart);
                if (m.favorite) heart.setTint(0xffbf3654);
                quick.add(m.favorite ? "取消收藏" : "收藏", heart, () -> select(dialog, 4));
            }
            quick.add("复制到", g.menuDrawable(R.drawable.ic_copy), () -> select(dialog, 1));
            quick.add("移动到", g.menuDrawable(R.drawable.ic_move), () -> select(dialog, 2));
            body.addView(quick, -1, -2);
            var tools = SheetMenu.group(g, body);
            menuRow(dialog, tools, 3, "重命名", R.drawable.ic_edit);
            if (m.live() && m.uri != null) menuRow(dialog, tools, 10, "提取实况视频", R.drawable.ic_live);
            if (g.security.enabled()) menuRow(dialog, tools, 9, "加入加密相册", R.drawable.ic_lock);
            if (m.remote != null && FolderPreview.canChoose(g, m))
                menuRow(dialog, tools, 11, "设为目录封面", R.drawable.ic_folder);
            String cover = m.remote != null && g.net.folders.inside() ? "设为顶级相册封面" : "设为相册封面";
            menuRow(dialog, tools, 8, cover, R.drawable.ic_photos);
            menuRow(dialog, SheetMenu.group(g, body), 5, "删除", R.drawable.ic_trash);
        }
        g.showScrollable(dialog, body);
    }

    private void menuRow(AppSheet dialog, LinearLayout group, int action, String name, int icon) {
        var row = SheetMenu.row(g, name, g.menuDrawable(icon), action == 5 || action == 7);
        g.taps.bind(row, v -> select(dialog, action));
        group.addView(row, -1, -2);
    }

    private void select(AppSheet dialog, int action) {
        dialog.dismiss();
        if (g.viewer != null && g.viewer.m == m) perform(action);
    }

    void perform(int action) {
        if (action == 11) {
            g.net.folderPreview.choose(g, m);
            return;
        }
        if (action == 10) {
            MotionExtract.start(g, m);
            return;
        }
        if (action == 9) {
            g.vault.transfer(List.of(m));
            return;
        }
        if (m.vault != null) {
            if (action == 7) g.vault.delete(List.of(m));
            return;
        }
        if (action == 8) {
            AlbumCovers.set(g, m);
            return;
        }
        if (action == 1 || action == 2) {
            chooseDestination(List.of(m), action == 2);
            return;
        }
        if (m.remote != null) {
            if (action == 0) {
                var local = RemoteActions.localFile(g, m);
                if (local != null && local.isFile()) RemoteActions.share(g, m);
                else new RemoteBatch(g, m).start();
                return;
            }
            if (action == 3) renameRemote();
            if (action == 5) g.net.confirmDelete(m);
            return;
        }
        switch (action) {
            case 0 ->
                    g.startActivity(
                            Intent.createChooser(
                                    new Intent(Intent.ACTION_SEND)
                                            .setType(m.mime)
                                            .putExtra(Intent.EXTRA_STREAM, m.uri)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                    "分享"));
            case 3 -> input("重命名", m.name, name -> write("_display_name", name));
            case 4 -> {
                boolean value = !m.favorite;
                confirm(
                        MediaStore.createFavoriteRequest(resolver, List.of(m.uri), value),
                        () -> g.favoriteChanged(m, value));
            }
            case 7 -> g.deletion.selected(List.of(m));
            case 5 -> MediaManagement.confirmTrash(g, List.of(m), () -> setTrashed(true));
            case 6 -> setTrashed(false);
        }
    }

    private void setTrashed(boolean trash) {
        confirm(MediaStore.createTrashRequest(resolver, List.of(m.uri), trash), () -> {
            if (!trash) {
                refresh();
                return;
            }
            if (g.viewer != null && g.viewer.m == m) g.viewer.close();
            g.batch.verifyTrash(List.of(m), false);
        });
    }

    // 只编辑主文件名，保留扩展名，避免改名后无法被网络相册识别。
    private void renameRemote() {
        int dot = m.name.lastIndexOf('.');
        String suffix = dot > 0 ? m.name.substring(dot) : "";
        String stem = m.name.substring(0, m.name.length() - suffix.length());
        var field = new EditText(g);
        field.setSingleLine();
        field.setText(stem);
        field.selectAll();
        g.prompt(suffix.isEmpty() ? "重命名" : "重命名（" + suffix + "）", field, "保存", () -> {
            String value = field.getText().toString().trim();
            if (value.isEmpty() || value.startsWith(".") || value.contains("/")
                    || value.contains("\\") || value.chars().anyMatch(Character::isISOControl)) {
                field.setError("名称无效");
                return false;
            }
            // 粘贴完整文件名时不重复追加扩展名。
            String name = !value.equals(stem) && value.toLowerCase(Locale.ROOT)
                    .endsWith(suffix.toLowerCase(Locale.ROOT)) ? value : value + suffix;
            if (!name.equals(m.name)) g.net.rename(m, name);
            return true;
        }, null);
    }

    void chooseDestination(List<Media> items, boolean move) {
        var networks = SavedConnection.destinations(g);
        var paths = new ArrayList<String>();
        boolean allFiles = android.os.Environment.isExternalStorageManager();
        boolean photo = items.stream().anyMatch(item -> !item.video());
        boolean video = items.stream().anyMatch(Media::video);
        // 跨相册选取时，不因首项所在目录而隐藏其他项目可用的目标。
        boolean sameFolder = m.remote == null && items.stream().allMatch(item -> m.path.equals(item.path));
        for (String path : g.albums.keySet()) {
            if (path.startsWith("net:") || !path.contains("/") || (sameFolder && path.equals(m.path)))
                continue;
            if (!allFiles && (video && path.startsWith("Pictures/") || photo && path.startsWith("Movies/"))) continue;
            paths.add(path);
        }
        var labels = new ArrayList<String>();
        labels.add("本机文件夹");
        if (!networks.isEmpty()) labels.add("浏览服务器");
        int shortcuts = labels.size();
        // 显示名称与相册页一致，实际传输仍使用原始相册标识。
        for (var connection : networks) labels.add(connection.label(g));
        for (String path : paths) labels.add(g.title(path));
        g.choose(move ? "移动到" : "复制到", labels.toArray(String[]::new),
                index -> g.menuDrawable(index == 0 || index >= shortcuts + networks.size()
                        ? R.drawable.ic_folder : R.drawable.ic_cloud), i -> {
            if (i == 0) {
                new AlbumTransfer(g, items, move).pickFolder(null);
            } else if (i < shortcuts) {
                String[] names = networks.stream().map(n -> n.label(g) + " · " + n.endpoint().host())
                        .toArray(String[]::new);
                g.choose("选择服务器", names, index -> g.menuDrawable(R.drawable.ic_cloud),
                        j -> upload(items, move, networks.get(j), true));
            } else if (i - shortcuts < networks.size()) {
                upload(items, move, networks.get(i - shortcuts), false);
            } else transfer(items, move, paths.get(i - shortcuts - networks.size()));
        });
    }

    private void upload(List<Media> items, boolean move, SavedConnection target, boolean browseServer) {
        g.security.access(target.key(),
                () -> new AlbumTransfer(g, items, move).upload(target, browseServer));
    }

    void input(String title, String value, java.util.function.Consumer<String> done) {
        EditText text = new EditText(g);
        text.setText(value);
        text.setSingleLine();
        g.prompt(
                title,
                text,
                "保存",
                () -> {
                    String name = text.getText().toString().trim();
                    if (name.isEmpty() || name.contains("/") || name.startsWith(".")) {
                        text.setError("名称无效");
                        return false;
                    }
                    done.accept(name);
                    return true;
                },
                null);
    }

    void confirm(PendingIntent intent, Runnable done) {
        g.approved = done;
        try {
            g.startIntentSenderForResult(intent.getIntentSender(), 2, null, 0, 0, 0);
        } catch (Exception e) {
            g.approved = null;
            g.toast("无法请求授权");
        }
    }

    void refresh() {
        if (g.viewer != null && g.viewer.m == m) g.viewer.close();
        g.reload();
    }

    void write(String key, String value) {
        confirm(
                MediaStore.createWriteRequest(resolver, List.of(m.uri)),
                () ->
                        g.task(
                                () -> {
                                    ContentValues values = new ContentValues();
                                    values.put(key, value);
                                    if (resolver.update(m.uri, values, null, null) == 0)
                                        throw new IllegalStateException();
                                },
                                this::refresh));
    }

    private void transfer(List<Media> items, boolean move, String path) {
        g.security.access(path, () -> transferAuthorized(items, move, path));
    }

    private void transferAuthorized(List<Media> items, boolean move, String path) {
        // 跨相册多选时，已经在目标目录的文件无需再移动。
        if (move && m.remote == null) {
            items = items.stream().filter(item -> !path.equals(item.path)).collect(java.util.stream.Collectors.toList());
            if (items.isEmpty()) return;
        }
        var transfer = new AlbumTransfer(g, items, move);
        if (!MediaDestination.mediaFolder(path, items.stream().anyMatch(item -> !item.video()),
                items.stream().anyMatch(Media::video))) {
            if (!android.os.Environment.isExternalStorageManager()) transfer.pickFolder(path);
            else transfer.toLocal(path);
            return;
        }
        if (move && m.remote == null) {
            var uris = new ArrayList<Uri>();
            for (var item : items) uris.add(item.uri);
            try {
                confirm(MediaStore.createWriteRequest(resolver, uris),
                        () -> transfer.moveLocal(path, this::refresh));
            } catch (IllegalArgumentException invalid) {
                g.toast("请少选几项再试");
            }
        } else transfer.toLocal(path);
    }

    void copy(String path, InputStream input, TransferBytes bytes, boolean verifyTarget, String volume) {
        copy(resolver, m, path, input, bytes, verifyTarget, volume);
    }

    // 后台同步沿用普通副本的待发布和失败回滚流程，不依赖界面生命周期。
    static Uri copy(ContentResolver resolver, Media m, String path, InputStream input,
            TransferBytes bytes, boolean verifyTarget, String volume) {
        ContentValues values = new ContentValues();
        values.put("relative_path", path);
        values.put("_display_name", m.name);
        values.put("mime_type", m.mime);
        long modified = 0;
        if (m.vault != null) {
            // 老记录只存了一个相册时间，缺少独立修改时间时沿用它，避免还原日期变成今天。
            modified = m.vault.modified() > 0 ? m.vault.modified() : m.time;
            if (m.vault.taken() > 0) values.put(MediaStore.MediaColumns.DATE_TAKEN, m.vault.taken());
            if (m.favorite) values.put(MediaStore.MediaColumns.IS_FAVORITE, 1);
        }
        values.put("is_pending", 1);
        // Download 目录使用下载集合，照片和视频集合会限制可写入的顶层目录。
        Uri collection = MediaDestination.downloads(path)
                ? MediaStore.Downloads.getContentUri(volume)
                : m.video() ? MediaStore.Video.Media.getContentUri(volume)
                : MediaStore.Images.Media.getContentUri(volume);
        Uri dest = resolver.insert(collection, values);
        if (dest == null || dest.equals(m.uri)) throw new IllegalStateException("未创建副本");
        // 写入、关闭、发布任一步失败都只回滚本次插入的目标记录。
        try {
            var file = resolver.openFileDescriptor(dest, "w");
            if (file == null) throw new IOException("无法打开目标文件");
            try (var out = new ParcelFileDescriptor.AutoCloseOutputStream(file)) {
                bytes.copy(input, out);
                PhotoTimes.restore(file, modified);
            }
            if (verifyTarget) {
                try (var original = VaultStore.original(resolver, dest);
                     var check = original.createInputStream()) {
                    bytes.verify(check);
                }
            }
            bytes.check();
            values.clear();
            values.put("is_pending", 0);
            if (resolver.update(dest, values, null, null) != 1) throw new IOException("未能发布副本");
            PhotoTimes.recheck(resolver, dest, modified);
        } catch (Exception failure) {
            try {
                if (resolver.delete(dest, null, null) != 1)
                    failure.addSuppressed(new IOException("未能清理副本"));
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new IllegalStateException(failure);
        }
        if (bytes.moving()) {
            try {
                DocumentFolder.checkSize(resolver, dest, m.size);
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }
        return dest;
    }
}
