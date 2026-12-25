package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.widget.EditText;

/** 目录卡片的操作只作用于选中的子目录，不修改网络相册根路径。 */
final class FolderActions {
    static void show(Gallery g, String path) {
        if (g.selection.active || g.net.server == null) return;
        String name = AlbumFolders.name(path);
        String album = g.album;
        int token = g.net.generation;
        boolean random = g.net.folderPreview.find(g, path) == null;
        String[] labels = {tr(R.string.ui_restore_cover), tr(R.string.ui_rename), tr(R.string.ui_clear_thumbnails)};
        int[] icons = {R.drawable.ic_restore, R.drawable.ic_edit, R.drawable.ic_trash};
        if (random) {
            labels = new String[]{tr(R.string.ui_random_folder_cover), labels[0], labels[1], labels[2]};
            icons = new int[]{R.drawable.ic_photos, icons[0], icons[1], icons[2]};
        }
        g.choose(name, labels, g.menuIcons(icons), index -> {
            if (token != g.net.generation || !album.equals(g.album)) return;
            if (random && index == 0) {
                RandomFolderCover.pick(g, album, path, token);
                return;
            }
            if (random) index--;
            if (index == 0) {
                g.net.folderPreview.resetCover(g, path);
                if (g.grid.getAdapter() instanceof Tiles tiles) tiles.folderChanged(path, null);
                g.toast(tr(R.string.ui_folder_cover_reset));
                return;
            }
            if (index == 2) {
                g.generating.confirmClear(album, path);
                return;
            }
            var field = new EditText(g);
            field.setSingleLine();
            field.setText(name);
            field.selectAll();
            g.prompt(tr(R.string.ui_rename_folder), field, tr(R.string.ui_save), () -> {
                if (token != g.net.generation || !album.equals(g.album)) return true;
                String next = field.getText().toString().trim();
                if (next.equals(name)) return true;
                if (next.isEmpty() || Server.hiddenFolder(next) || next.startsWith(".") || (next.endsWith("$") && (g.net.server == null || !g.net.server.sftp()))
                        || next.contains("/") || next.contains("\\")
                        || next.chars().anyMatch(Character::isISOControl)
                        || next.equalsIgnoreCase("System Volume Information")
                        || next.equalsIgnoreCase("$RECYCLE.BIN")) {
                    field.setError(tr(R.string.ui_invalid_folder_name));
                    return false;
                }
                g.net.renameFolder(path, next);
                return true;
            }, null);
        });
    }
}
