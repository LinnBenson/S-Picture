package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.EditText;

import java.util.function.Consumer;

/** 只使用系统选择器授予的临时读取权限，导入后不保留文件地址。 */
final class SftpPicker {
    private static final int REQUEST = 81;
    record Imported(SftpIdentity identity, String name) {}

    private final Gallery g;
    private Consumer<Imported> pending;
    private int revision;

    SftpPicker(Gallery gallery) { g = gallery; }

    boolean picking() { return pending != null; }

    void choose(Consumer<Imported> action) {
        if (pending != null) return;
        revision++;
        pending = action;
        try {
            g.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQUEST);
        } catch (android.content.ActivityNotFoundException unavailable) {
            pending = null;
            g.toast(tr(R.string.ui_no_file_picker_found));
        }
    }

    boolean result(int request, int code, Intent data) {
        if (request != REQUEST) return false;
        var action = pending;
        pending = null;
        Uri uri = data == null ? null : data.getData();
        if (action == null || code != Activity.RESULT_OK || uri == null) return true;
        if (!"content".equals(uri.getScheme())) {
            g.toast(tr(R.string.ui_choose_a_readable_private_key_file));
            return true;
        }
        int token = revision;
        g.io.execute(() -> {
            try (var input = g.getContentResolver().openInputStream(uri)) {
                var imported = new Imported(SftpIdentity.read(input), name(uri));
                g.runOnUiThread(() -> {
                    if (token == revision && !g.isDestroyed() && g.foreground()) action.accept(imported);
                });
            } catch (Exception error) {
                String message = error instanceof SftpIdentity.Invalid ? error.getMessage() : tr(R.string.ui_cannot_read_private_key);
                g.runOnUiThread(() -> {
                    if (token == revision && !g.isDestroyed()) g.toast(message);
                });
            }
        });
        return true;
    }

    private String name(Uri uri) {
        try (var cursor = g.getContentResolver().query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // 文档提供方可以只提供文件流。
        }
        return tr(R.string.ui_private_key_selected);
    }

    // 重新登录、传输和后台任务共用同一个入口，私钥模式不会退回密码认证。
    void prompt(String key, String title, String button, Consumer<NetworkLogin> action) {
        if (NetworkLogin.usesKey(g, key)) {
            choose(file -> g.security.access(key, () -> {
                if (file.identity.encrypted) ask(key, title, button, file.identity, action);
                else action.accept(new NetworkLogin("", file.identity, NetworkLogin.remember(g, key)));
            }));
        } else ask(key, title, button, null, action);
    }

    private void ask(String key, String title, String button, SftpIdentity identity,
            Consumer<NetworkLogin> action) {
        var input = new EditText(g);
        input.setSingleLine();
        input.setInputType(129);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setHint(identity == null ? tr(R.string.ui_password) : tr(R.string.ui_key_passphrase));
        g.prompt(title, input, button, () -> {
            if (identity != null && input.length() == 0) {
                input.setError(tr(R.string.ui_enter_key_passphrase));
                return false;
            }
            var login = new NetworkLogin(input.getText().toString(), identity, NetworkLogin.remember(g, key));
            input.setText("");
            action.accept(login);
            return true;
        }, () -> input.setText(""));
    }
}
