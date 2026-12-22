package io.todu.spicture;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Process;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** 从系统分享授权中读取原件信息，不解码图片，也不接受调用方提供的本机路径。 */
final class SharedMedia {
    static List<Media> read(Context context, Intent intent) throws IOException {
        var sources = new LinkedHashSet<Uri>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) sources.add(uri);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (streams != null) sources.addAll(streams);
        } else throw new IOException();
        var clip = intent.getClipData();
        if (sources.isEmpty() && clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) sources.add(uri);
            }
        }
        if (sources.isEmpty()) throw new IOException();
        var items = new ArrayList<Media>(sources.size());
        for (Uri uri : sources) {
            if (Thread.currentThread().isInterrupted()) throw new IOException();
            items.add(describe(context, uri, items.size() + 1));
        }
        return items;
    }

    private static Media describe(Context context, Uri uri, int index) throws IOException {
        // 不借用图库自身的广泛读取权限替外部调用方打开未授权内容。
        if (uri == null || !"content".equals(uri.getScheme()) || uri.getAuthority() == null
                || uri.getAuthority().contains("@") || uri.getAuthority().startsWith(context.getPackageName() + ".")
                || context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
            throw new IOException();
        var resolver = context.getContentResolver();
        String name = null;
        long size = -1;
        String[] fields = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        try (var row = resolver.query(uri, fields, null, null, null)) {
            if (row != null && row.moveToFirst()) {
                int label = row.getColumnIndex(fields[0]);
                int length = row.getColumnIndex(fields[1]);
                if (label >= 0) name = row.getString(label);
                if (length >= 0 && !row.isNull(length)) size = row.getLong(length);
            }
        } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
            // 只提供流的应用没有文件名和大小。
        }
        if (name == null || name.isBlank() || name.startsWith(".") || name.contains("/")
                || name.contains("\\") || name.chars().anyMatch(Character::isISOControl))
            name = "Share-" + index;
        String type = resolver.getType(uri);
        String mime = MediaFormats.resolve(name, type != null && !type.contains("*") ? type : null);
        if (mime == null) throw new IOException();
        if (!name.contains(".")) {
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            if (extension != null) name += "." + extension;
        }
        return new Media(uri, name, "", mime, System.currentTimeMillis(), size, 0, 0, false, false);
    }
}
