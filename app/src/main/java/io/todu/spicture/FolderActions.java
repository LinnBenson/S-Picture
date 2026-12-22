package io.todu.spicture;

import android.widget.EditText;

/** 目录卡片的操作只作用于选中的子目录，不修改网络相册根路径。 */
final class FolderActions {
    static void show(Gallery g, String path) {
        if (g.selection.active || g.net.server == null) return;
        String name = AlbumFolders.name(path);
        String album = g.album;
        int token = g.net.generation;
        g.choose(name, new String[]{"重置目录封面", "清除缩略图缓存", "重命名"},
                g.menuIcons(R.drawable.ic_restore, R.drawable.ic_trash, R.drawable.ic_edit), index -> {
            if (token != g.net.generation || !album.equals(g.album)) return;
            if (index == 0) {
                g.net.folderPreview.resetCover(g, path);
                if (g.grid.getAdapter() instanceof Tiles tiles) tiles.folderChanged(path, null);
                g.toast("已重置目录封面");
                return;
            }
            if (index == 1) {
                g.generating.confirmClear(album, path);
                return;
            }
            var field = new EditText(g);
            field.setSingleLine();
            field.setText(name);
            field.selectAll();
            g.prompt("重命名目录", field, "确定", () -> {
                if (token != g.net.generation || !album.equals(g.album)) return true;
                String next = field.getText().toString().trim();
                if (next.equals(name)) return true;
                if (next.isEmpty() || next.startsWith(".") || (next.endsWith("$") && (g.net.server == null || !g.net.server.sftp()))
                        || next.contains("/") || next.contains("\\")
                        || next.chars().anyMatch(Character::isISOControl)
                        || next.equalsIgnoreCase("System Volume Information")
                        || next.equalsIgnoreCase("$RECYCLE.BIN")) {
                    field.setError("目录名称无效");
                    return false;
                }
                g.net.renameFolder(path, next);
                return true;
            }, null);
        });
    }
}
