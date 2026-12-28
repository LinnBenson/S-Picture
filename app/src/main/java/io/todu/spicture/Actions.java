package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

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
            detail(facts, R.drawable.ic_date, java.time.format.DateTimeFormatter
                    .ofPattern("yyyy.MM.dd · HH:mm:ss", AppLanguage.locale())
                    .format(java.time.Instant.ofEpochMilli(m.time).atZone(java.time.ZoneId.systemDefault())));
        } else viewer.details.load(viewer, this, facts);
        g.divider(facts, 6);
        String size = android.text.format.Formatter.formatFileSize(AppLanguage.context(), m.size);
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
            var tools = SheetMenu.group(g, body);
            menuRow(dialog, tools, 9, tr(R.string.ui_decrypt_and_restore), R.drawable.ic_restore);
            if (!m.video()) menuRow(dialog, tools, 12, tr(R.string.vault_read_minute), R.drawable.ic_clock);
            menuRow(dialog, SheetMenu.group(g, body), 7, tr(R.string.ui_delete_permanently), R.drawable.ic_trash);
        } else if (m.trash && m.remote == null) {
            menuRow(dialog, SheetMenu.group(g, body), 6, tr(R.string.ui_restore), R.drawable.ic_restore);
            menuRow(dialog, SheetMenu.group(g, body), 7, tr(R.string.ui_delete_permanently), R.drawable.ic_trash);
        } else {
            var quick = new SheetMenu.Shortcuts(g);
            quick.add(tr(R.string.ui_share), g.menuDrawable(R.drawable.ic_share), () -> select(dialog, 0));
            if (m.remote == null) {
                var heart = g.menuDrawable(m.favorite ? R.drawable.ic_favorite : R.drawable.ic_heart);
                if (m.favorite) heart.setTint(AppTheme.color(0xffbf3654, 0xffff8ba3));
                quick.add(m.favorite ? tr(R.string.ui_remove_from_favorites) : tr(R.string.ui_favorite), heart, () -> select(dialog, 4));
            }
            quick.add(tr(R.string.ui_copy_to), g.menuDrawable(R.drawable.ic_copy), () -> select(dialog, 1));
            quick.add(tr(R.string.ui_move_to), g.menuDrawable(R.drawable.ic_move), () -> select(dialog, 2));
            body.addView(quick, -1, -2);
            var tools = SheetMenu.group(g, body);
            menuRow(dialog, tools, 3, tr(R.string.ui_rename), R.drawable.ic_edit);
            if (m.live() && m.uri != null) menuRow(dialog, tools, 10, tr(R.string.ui_extract_motion_video), R.drawable.ic_live);
            if (g.security.enabled()) menuRow(dialog, tools, 9, tr(R.string.ui_add_to_encrypted_album), R.drawable.ic_lock);
            if (m.remote != null && FolderPreview.canChoose(g, m))
                menuRow(dialog, tools, 11, tr(R.string.ui_set_as_folder_cover), R.drawable.ic_folder);
            String cover = m.remote != null && g.net.folders.inside() ? tr(R.string.ui_set_as_main_album_cover) : tr(R.string.ui_set_as_album_cover);
            menuRow(dialog, tools, 8, cover, R.drawable.ic_photos);
            menuRow(dialog, SheetMenu.group(g, body), 5, tr(R.string.ui_delete), R.drawable.ic_trash);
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
        if (g.viewer != null && g.viewer.m == m) {
            // 展开菜单不碰播放器，真正执行文件操作时再暂停。
            if (m.video()) g.viewer.pause();
            perform(action);
        }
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
            if (action == 12 && !m.video()) VaultReadCopy.offer(g, m);
            if (action == 7) g.vault.delete(List.of(m));
            return;
        }
        if (action == 8) {
            AlbumCovers.set(g, m);
            return;
        }
        if (action == 3) {
            renameFile();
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
                                    tr(R.string.ui_share)));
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

    // 本机和网络文件共用输入框，扩展名仅在标题中展示。
    private void renameFile() {
        int dot = m.name.lastIndexOf('.');
        String suffix = dot > 0 ? m.name.substring(dot) : "";
        String stem = m.name.substring(0, m.name.length() - suffix.length());
        var field = new EditText(g);
        field.setSingleLine();
        field.setText(stem);
        field.selectAll();
        String title = suffix.isEmpty() ? tr(R.string.ui_rename) : tr(R.string.ui_rename_with_extension, suffix);
        g.prompt(title, field, tr(R.string.ui_save), () -> {
            String name = renamedFile(stem, suffix, field.getText().toString());
            if (name == null) {
                field.setError(tr(R.string.ui_invalid_name));
                return false;
            }
            if (name.equals(m.name)) return true;
            if (m.remote != null) g.net.rename(m, name);
            else renameLocal(name);
            return true;
        }, null);
    }

    // 粘贴同格式的完整文件名时去掉一次后缀，再按原件的大小写拼回。
    private static String renamedFile(String stem, String suffix, String input) {
        String value = input.trim();
        if (value.equals(stem)) return stem + suffix;
        if (!suffix.isEmpty() && value.regionMatches(true, value.length() - suffix.length(),
                suffix, 0, suffix.length()))
            value = value.substring(0, value.length() - suffix.length()).trim();
        if (value.isEmpty() || value.startsWith(".") || value.contains("/") || value.contains("\\")
                || value.chars().anyMatch(Character::isISOControl)
                || (suffix.isEmpty() && value.contains("."))) return null;
        return value + suffix;
    }

    void chooseDestination(List<Media> items, boolean move) {
        var networks = SavedConnection.destinations(g);
        var paths = new ArrayList<String>();
        // 跨相册选取时，不因首项所在目录而隐藏其他项目可用的目标。
        boolean sameFolder = m.remote == null && items.stream().allMatch(item -> m.path.equals(item.path));
        for (String path : g.albums.keySet()) {
            if (path.startsWith("net:") || !path.contains("/") || (sameFolder && path.equals(m.path)))
                continue;
            paths.add(path);
        }
        var labels = new ArrayList<String>();
        labels.add(tr(R.string.ui_local_folder));
        if (!networks.isEmpty()) labels.add(tr(R.string.ui_browse_server));
        int shortcuts = labels.size();
        // 显示名称与相册页一致，实际传输仍使用原始相册标识。
        for (var connection : networks) labels.add(connection.label(g));
        for (String path : paths) labels.add(g.title(path));
        g.choose(move ? tr(R.string.ui_move_to) : tr(R.string.ui_copy_to), labels.toArray(String[]::new),
                index -> g.menuDrawable(index == 0 || index >= shortcuts + networks.size()
                        ? R.drawable.ic_folder : R.drawable.ic_cloud), i -> {
            if (i == 0) {
                new AlbumTransfer(g, items, move).pickFolder(null);
            } else if (i < shortcuts) {
                String[] names = networks.stream().map(n -> n.label(g) + " · " + n.endpoint().host())
                        .toArray(String[]::new);
                g.choose(tr(R.string.ui_select_server), names, index -> g.menuDrawable(R.drawable.ic_cloud),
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

    void confirm(PendingIntent intent, Runnable done) {
        g.approved = done;
        try {
            g.startIntentSenderForResult(intent.getIntentSender(), 2, null, 0, 0, 0);
        } catch (Exception e) {
            g.approved = null;
            g.toast(tr(R.string.ui_could_not_request_access));
        }
    }

    void refresh() {
        if (g.viewer != null && g.viewer.m == m) g.viewer.close();
        g.reload();
    }

    private void renameLocal(String name) {
        confirm(
                MediaStore.createWriteRequest(resolver, List.of(m.uri)),
                () ->
                        g.task(
                                () -> {
                                    ContentValues values = new ContentValues();
                                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                                    if (resolver.update(m.uri, values, null, null) == 0)
                                        throw new IllegalStateException();
                                    BackupJob.relocate(g, m.path, m.uri);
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
            transfer.pickFolder(path);
            return;
        }
        if (move && m.remote == null) {
            var uris = new ArrayList<Uri>();
            for (var item : items) uris.add(item.uri);
            try {
                confirm(MediaStore.createWriteRequest(resolver, uris),
                        () -> transfer.moveLocal(path, this::refresh));
            } catch (IllegalArgumentException invalid) {
                g.toast(tr(R.string.ui_try_selecting_fewer_items));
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
        if (dest == null || dest.equals(m.uri)) throw new IllegalStateException(tr(R.string.ui_could_not_create_copy));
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
                    failure.addSuppressed(new IOException(tr(R.string.ui_could_not_remove_copy)));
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
