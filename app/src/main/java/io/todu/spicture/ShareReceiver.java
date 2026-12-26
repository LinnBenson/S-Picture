package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.os.Bundle;
import android.provider.MediaStore;
import android.widget.LinearLayout;
import android.widget.ProgressBar;

import java.io.*;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 分享任务独立于正在浏览的相册，关闭后归还来源应用的临时读取授权。 */
public final class ShareReceiver extends Gallery {
    private AppSheet chooser;
    private List<Media> items;
    private Map<String, String> volumes;
    private boolean photos, videos;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        chooser = sheet();
        chooser.setOnCancelListener(dialog -> finish());
        var body = sheetBody(chooser, tr(R.string.ui_save_to));
        var loading = new ProgressBar(this);
        body.addView(loading, -1, dp(48));
        showScrollable(chooser, body);
        io.execute(() -> {
            try {
                items = SharedMedia.read(this, getIntent());
                photos = items.stream().anyMatch(item -> !item.video());
                videos = items.stream().anyMatch(Media::video);
                volumes = destinations();
                var networks = SavedConnection.destinations(this);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    body.removeView(loading);
                    populate(SheetMenu.group(this, body), networks);
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    toast(tr(R.string.ui_cannot_read_shared_photos_or_videos));
                    finish();
                });
            }
        });
    }

    // 只查询目录与存储卷，不创建整库媒体对象，也不生成封面。
    private Map<String, String> destinations() {
        var paths = new LinkedHashMap<String, String>();
        var args = Media.queryArgs(null);
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE);
        String[] fields = {"relative_path", "volume_name"};
        var uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
        try (var rows = getContentResolver().query(uri, fields, args, null)) {
            while (rows != null && rows.moveToNext()) {
                if (Thread.currentThread().isInterrupted()) break;
                String path = rows.getString(0);
                if (path == null || !path.endsWith("/") || path.length() < 2
                        || MediaDestination.BASE.equals(path) || paths.containsKey(path)) continue;
                if (!hidden(path)) paths.put(path, rows.getString(1));
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
            // 未授权浏览本机相册时仍可保存到默认目录或已有网络相册。
        }
        return paths;
    }

    private void populate(LinearLayout body, List<SavedConnection> networks) {
        add(body, "S Picture", R.drawable.ic_folder, () -> security.access(MediaDestination.BASE, () -> {
            var transfer = new AlbumTransfer(this, items, false);
            if (!videos) {
                transfer.toLocal(null);
                return;
            }
            // 视频集合可能拒绝 Pictures 路径，混合分享也统一走已授权的同一目录。
            io.execute(() -> {
                MediaDestination.ensureFolder("");
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed())
                        transfer.pickFolder(MediaDestination.BASE, MediaStore.VOLUME_EXTERNAL_PRIMARY);
                });
            });
        }));
        var seen = new HashSet<String>();
        var duplicate = new HashSet<String>();
        seen.add("S Picture");
        for (var album : networks) {
            String name = title(album.key());
            if (!seen.add(name)) duplicate.add(name);
        }
        var labels = new LinkedHashMap<String, String>();
        for (String path : volumes.keySet()) {
            String name = prefs.getString("albumName:" + path, AlbumFolders.name(path));
            labels.put(path, name);
            if (!seen.add(name)) duplicate.add(name);
        }
        for (var album : networks) {
            String name = title(album.key());
            if (duplicate.contains(name)) name += " · " + album.endpoint().host();
            add(body, name, R.drawable.ic_cloud, () -> security.access(album.key(),
                    () -> new AlbumTransfer(this, items, false).upload(album, false)));
        }
        for (var entry : labels.entrySet()) {
            String path = entry.getKey();
            String name = entry.getValue();
            if (duplicate.contains(name)) name += " · " + path;
            add(body, name, R.drawable.ic_folder, () -> security.access(path, () -> select(path)));
        }
    }

    private void add(LinearLayout body, String name, int icon, Runnable action) {
        var row = SheetMenu.row(this, name, menuDrawable(icon), false);
        taps.bind(row, v -> action.run());
        body.addView(row, -1, -2);
    }

    private void select(String path) {
        var transfer = new AlbumTransfer(this, items, false);
        if (MediaDestination.mediaFolder(path, photos, videos) || MediaDestination.downloads(path)) transfer.toLocal(path);
        else transfer.pickFolder(path, volumes.get(path));
    }

    void save(Media item, String path, InputStream input, TransferBytes bytes) throws Exception {
        String volume = path == null ? MediaStore.VOLUME_EXTERNAL_PRIMARY : volumes.get(path);
        if (path == null) path = MediaDestination.BASE;
        MediaDestination.save(this, item, path, volume, input, bytes, null);
    }

    // 少数云端提供方只给流。选定目标后才暂存，取到实际长度后仍走原有完整性检查。
    void copyStream(Media item, String path, ServerUpload writer, DocumentFolder folder,
            ReadCancellation signal) throws Exception {
        File temp = CacheParts.create("incoming-", "", getCacheDir());
        try {
            try (var input = getContentResolver().openInputStream(item.uri);
                    var output = new FileOutputStream(temp)) {
                if (input == null) throw new IOException();
                byte[] buffer = new byte[65536];
                while (!signal.getAsBoolean()) {
                    int n = input.read(buffer);
                    if (n < 0) break;
                    output.write(buffer, 0, n);
                }
            }
            long size = temp.length();
            if (signal.getAsBoolean() || size == 0) throw new IOException();
            var source = new Media(item.uri, item.name, "", item.mime, item.time, size, 0, 0, false, false);
            var bytes = new TransferBytes(size, false, signal);
            try (var input = new FileInputStream(temp)) {
                if (writer != null) writer.put(source, input, false, bytes);
                else if (folder != null) folder.copy(source, input, bytes);
                else save(source, path, input, bytes);
            }
        } finally {
            CacheParts.finish(temp);
        }
    }

    void complete(int count, int total, boolean cancelled, Exception error) {
        if (cancelled && count == 0) return;
        if (count == total && error == null) toast(tr(R.string.ui_saved_prefix) + count + tr(R.string.ui_item_unit));
        else if (count > 0) toast(tr(R.string.ui_saved_prefix) + count + tr(R.string.ui_items_remaining) + (total - count) + tr(R.string.ui_items_not_saved));
        else {
            toast(tr(R.string.ui_save_failed));
            return;
        }
        finish();
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onDestroy() {
        if (chooser != null) chooser.dismiss();
        super.onDestroy();
    }
}
