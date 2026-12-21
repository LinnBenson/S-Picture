package io.todu.spicture;

import android.content.ContentResolver;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;

/** 使用系统选择器授予的目录权限，只创建新文档，不持久化授权。 */
final class DocumentFolder {
    private final ContentResolver resolver;
    private final Uri parent;
    private final HashSet<String> names = new HashSet<>();
    private final HashSet<String> ids = new HashSet<>();

    DocumentFolder(ContentResolver resolver, Uri tree, TransferBytes bytes) throws IOException {
        this.resolver = resolver;
        String id = DocumentsContract.getTreeDocumentId(tree);
        parent = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        var children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME};
        try (var cursor = resolver.query(children, columns, null, null, null)) {
            if (cursor == null) throw new IOException("无法读取目标文件夹");
            while (cursor.moveToNext()) {
                bytes.check();
                ids.add(cursor.getString(0));
                names.add(cursor.getString(1));
            }
        }
    }

    private String available(String name) throws IOException {
        if (name.isEmpty() || name.contains("/") || name.contains("\\")
                || name.equals(".") || name.equals("..")) throw new IOException("文件名无效");
        int dot = name.lastIndexOf('.');
        if (dot <= 0) dot = name.length();
        String candidate = name;
        for (int i = 1; names.contains(candidate); i++)
            candidate = name.substring(0, dot) + " (" + i + ")" + name.substring(dot);
        return candidate;
    }

    void copy(Media item, InputStream input, TransferBytes bytes, boolean move) throws IOException {
        bytes.check();
        String name = available(item.name);
        Uri file = DocumentsContract.createDocument(resolver, parent, item.mime, name);
        if (file == null || file.equals(item.uri) || !ids.add(DocumentsContract.getDocumentId(file)))
            throw new IOException("未创建新文件");
        names.add(name);
        try {
            try (var out = resolver.openOutputStream(file, "w")) {
                bytes.copy(input, out);
            }
            if (move) {
                try (var check = resolver.openInputStream(file)) {
                    bytes.verify(check);
                }
            }
            bytes.check();
        } catch (IOException | RuntimeException failure) {
            // 文件提供方可能不支持删除，只尝试回滚本次创建的文档。
            try {
                DocumentsContract.deleteDocument(resolver, file);
            } catch (IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }
}
