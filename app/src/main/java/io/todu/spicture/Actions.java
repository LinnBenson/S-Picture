package io.todu.spicture;

import static android.view.Gravity.*;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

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

    // 原图可能来自外部存储，详情面板先显示媒体库已有信息。
    void metadata(LinearLayout body) {
        LinearLayout extra = g.box(true);
        body.addView(extra, -1, -2);
        g.io.execute(
                () -> {
                    try (InputStream input = resolver.openInputStream(m.uri)) {
                        var exif = new android.media.ExifInterface(input);
                        String model = exif.getAttribute("Model");
                        double aperture = exif.getAttributeDouble("FNumber", 0);
                        double seconds = exif.getAttributeDouble("ExposureTime", 0);
                        int iso = exif.getAttributeInt("ISOSpeedRatings", 0);
                        StringJoiner params = new StringJoiner("    ");
                        if (aperture > 0) params.add("ƒ/" + aperture);
                        if (seconds > 0)
                            params.add(
                                    (seconds < 1
                                                    ? "1/" + Math.round(1 / seconds)
                                                    : String.valueOf(seconds))
                                            + " 秒");
                        if (iso > 0) params.add("ISO " + iso);
                        g.runOnUiThread(
                                () -> {
                                    if (g.isDestroyed()) return;
                                    if (model != null) detail(extra, R.drawable.ic_camera, model);
                                    if (params.length() > 0)
                                        detail(extra, R.drawable.ic_exposure, params.toString());
                                });
                    } catch (Exception ignored) {
                    }
                });
    }

    LinearLayout details() {
        var facts = g.box(true);
        facts.setPadding(g.dp(16), 0, g.dp(16), g.dp(12));
        var filename = g.label(m.name, Screen.BODY, true);
        filename.setMaxLines(2);
        g.pad(filename, 6, 4);
        filename.setEllipsize(android.text.TextUtils.TruncateAt.END);
        facts.addView(filename);
        detail(
                facts,
                R.drawable.ic_date,
                android.text.format.DateFormat.format("yyyy.MM.dd · HH:mm:ss", m.time)
                        .toString());
        g.divider(facts, 6);
        String size = android.text.format.Formatter.formatFileSize(g, m.size);
        String format = m.mime.substring(m.mime.lastIndexOf('/') + 1).toUpperCase(Locale.ROOT);
        if (m.live()) format += m.pairedVideo == null ? " + MP4" : " + MOV";
        detail(facts, R.drawable.ic_file, format + "  ·  " + size);
        if (m.width > 0) detail(facts, R.drawable.ic_size, m.width + " × " + m.height);
        detail(facts, R.drawable.ic_folder, m.path);
        if (!m.video()) metadata(facts);
        return facts;
    }

    void menu() {
        var dialog = g.sheet();
        var actions = g.sheetBody(dialog, "更多");

        String[] names = {
            "分享", "复制到", "移动到", "重命名", m.favorite ? "取消收藏" : "收藏", "删除", "恢复", "彻底删除",
            m.remote != null && g.net.folders.inside() ? "设为顶级相册封面" : "设为相册封面",
            m.vault != null ? "解除加密并还原" : "添加到加密相册", "提取实况视频", "设为目录封面"
        };
        int[] order =
                m.vault != null ? new int[] {9}
                        : m.remote != null ? new int[] {0, 10, 1, 2, 3, 9, 11, 8, 5}
                        : m.trash ? new int[] {6, 7} : new int[] {0, 10, 4, 1, 2, 3, 9, 8, 5};
        for (int action : order) {
            if (action == 11 && !FolderPreview.canChoose(g, m)) continue;
            if (action == 10 && (!m.live() || m.uri == null)) continue;
            if (action == 9 && !g.security.enabled()) continue;
            if (action == 5 || action == 7) g.divider(actions, 52);
            LinearLayout row = g.box(false);
            g.pad(row, 12, 0);
            ImageView icon = new ImageView(g);
            g.icon(
                    icon,
                    new int[] {
                                R.drawable.ic_share,
                                R.drawable.ic_copy,
                                R.drawable.ic_move,
                                R.drawable.ic_edit,
                                m.favorite ? R.drawable.ic_favorite : R.drawable.ic_heart,
                                R.drawable.ic_trash,
                                R.drawable.ic_restore,
                                R.drawable.ic_trash,
                                R.drawable.ic_photos,
                                m.vault != null ? R.drawable.ic_restore : R.drawable.ic_lock,
                                R.drawable.ic_live,
                                R.drawable.ic_folder
                            }
                            [action]);
            g.tint(icon, action == 5 || action == 7 ? Screen.DANGER : Screen.BLUE);
            g.pad(icon, 9, 9);
            row.addView(icon, g.dp(40), g.dp(40));
            var label = g.label(names[action], Screen.BODY, false);
            if (action == 5 || action == 7) label.setTextColor(Screen.DANGER);
            row.addView(label);
            g.feedback(row);
            g.taps.bind(
                    row,
                    v -> {
                        dialog.dismiss();
                        if (g.viewer != null && g.viewer.m == m) perform(action);
                    });
            actions.addView(row, -1, g.dp(50));
        }
        g.showScrollable(dialog, actions);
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
        if (m.vault != null) return;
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
        g.prompt(suffix.isEmpty() ? "重命名" : "重命名（" + suffix + "）", field, "确定", () -> {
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
        boolean photo = items.stream().anyMatch(item -> !item.video());
        boolean video = items.stream().anyMatch(Media::video);
        // 跨相册选取时，不因首项所在目录而隐藏其他项目可用的目标。
        boolean sameFolder = m.remote == null && items.stream().allMatch(item -> m.path.equals(item.path));
        for (String path : g.albums.keySet()) {
            if (path.startsWith("net:") || !path.contains("/") || (sameFolder && path.equals(m.path)))
                continue;
            if (video && path.startsWith("Pictures/") || photo && path.startsWith("Movies/")) continue;
            paths.add(path);
        }
        var labels = new ArrayList<String>();
        labels.add("本机文件夹");
        if (!networks.isEmpty()) labels.add("网络服务器");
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
                g.choose("网络服务器", names, index -> g.menuDrawable(R.drawable.ic_cloud),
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
                "确定",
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
        var transfer = new AlbumTransfer(g, items, move);
        // 媒体库能索引普通目录，但不一定允许在其中创建或移动媒体。
        if (!path.startsWith("DCIM/") && !path.startsWith("Pictures/") && !path.startsWith("Movies/")) {
            transfer.pickFolder(path);
            return;
        }
        if (move && m.remote == null) {
            var uris = new ArrayList<Uri>();
            for (var item : items) if (!path.equals(item.path)) uris.add(item.uri);
            try {
                confirm(MediaStore.createWriteRequest(resolver, uris),
                        () -> transfer.moveLocal(path, this::refresh));
            } catch (IllegalArgumentException invalid) {
                g.toast("请少选几项再试");
            }
        } else transfer.toLocal(path);
    }

    void copy(String path, InputStream input, TransferBytes bytes) {
        copy(path, input, bytes, false, MediaStore.VOLUME_EXTERNAL);
    }

    void copy(String path, InputStream input, TransferBytes bytes, boolean verifyTarget, String volume) {
        ContentValues values = new ContentValues();
        values.put("relative_path", path);
        values.put("_display_name", m.name);
        values.put("mime_type", m.mime);
        values.put("is_pending", 1);
        Uri dest =
                resolver.insert(
                        m.video()
                                ? MediaStore.Video.Media.getContentUri(volume)
                                : MediaStore.Images.Media.getContentUri(volume),
                        values);
        if (dest == null || dest.equals(m.uri)) throw new IllegalStateException("未创建副本");
        // 写入、关闭、发布任一步失败都只回滚本次插入的目标记录。
        try {
            try (OutputStream out = resolver.openOutputStream(dest)) {
                bytes.copy(input, out);
            }
            if (verifyTarget) {
                try (var check = resolver.openInputStream(dest)) {
                    bytes.verify(check);
                }
            }
            bytes.check();
            values.clear();
            values.put("is_pending", 0);
            if (resolver.update(dest, values, null, null) != 1) throw new IOException("未能发布副本");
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
    }
}
