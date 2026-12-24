package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import java.util.List;
import java.util.Locale;

/** 仅复用系统授予的本机目录权限，按卷和完整路径段匹配，不把其他提供方的文档 ID 当成本机路径。 */
final class AlbumAccess {
    static final int REQUEST = 85;
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final int FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private final List<UriPermission> grants;

    AlbumAccess(Context context) {
        grants = context.getContentResolver().getPersistedUriPermissions();
    }

    static String volume(Gallery g, String path) {
        var items = g.albums.get(path);
        return items == null || items.isEmpty() ? MediaStore.VOLUME_EXTERNAL_PRIMARY
                : MediaStore.getVolumeName(items.get(0).uri);
    }

    private static String id(String volume, String path) {
        String disk = MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volume)
                ? "primary" : volume.toUpperCase(Locale.ROOT);
        return disk + ":" + (path.endsWith("/") ? path.substring(0, path.length() - 1) : path);
    }

    static boolean covers(String root, String target) {
        int split = target.indexOf(':');
        if (split <= 0 || target.indexOf('\\') >= 0 || root.indexOf(':') != split
                || !root.regionMatches(true, 0, target, 0, split)) return false;
        String path = target.substring(split + 1);
        for (String name : path.split("/", -1))
            if (name.isEmpty() || name.equals(".") || name.equals("..")) return false;
        String parent = root.substring(split + 1);
        return !parent.isEmpty() && (path.equals(parent) || path.startsWith(parent + "/"));
    }

    private static boolean matches(Uri tree, String target) {
        return AUTHORITY.equals(tree.getAuthority()) && DocumentsContract.isTreeUri(tree)
                && covers(DocumentsContract.getTreeDocumentId(tree), target);
    }

    Uri folder(String volume, String path) {
        String target = id(volume, path);
        for (var grant : grants) {
            if (grant.isReadPermission() && grant.isWritePermission() && matches(grant.getUri(), target))
                return DocumentsContract.buildDocumentUriUsingTree(grant.getUri(), target);
        }
        return null;
    }

    static Uri child(Uri folder, String name) {
        if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals(".."))
            throw new IllegalArgumentException(tr(R.string.ui_invalid_file_name));
        return DocumentsContract.buildDocumentUriUsingTree(folder,
                DocumentsContract.getDocumentId(folder) + "/" + name);
    }

    static Intent picker(String volume, String path) {
        var intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(FLAGS);
        if (volume != null && path != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri(AUTHORITY, id(volume, path)));
        return intent;
    }

    record Request(String volume, String path, Runnable granted) {}

    static void request(Gallery g, String volume, String path, Runnable granted) {
        if (g.directoryRequest != null) return;
        g.directoryRequest = new Request(volume, path, granted);
        try {
            g.startActivityForResult(picker(volume, path).addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                    REQUEST);
        } catch (RuntimeException unavailable) {
            g.directoryRequest = null;
            g.toast(tr(R.string.ui_could_not_open_folder_picker));
        }
    }

    static void result(Gallery g, Intent data) {
        var request = g.directoryRequest;
        g.directoryRequest = null;
        if (request == null || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        if (!matches(tree, id(request.volume(), request.path()))) {
            g.toast(tr(R.string.ui_select) + request.path() + tr(R.string.ui_or_its_parent_folder));
            return;
        }
        try {
            g.getContentResolver().takePersistableUriPermission(tree, FLAGS);
        } catch (SecurityException denied) {
            g.toast(tr(R.string.ui_read_and_write_access_not_granted));
            return;
        }
        request.granted().run();
    }
}
