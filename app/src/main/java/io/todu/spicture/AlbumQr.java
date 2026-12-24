package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.ImageView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import com.journeyapps.barcodescanner.BarcodeView;
import com.journeyapps.barcodescanner.CameraPreview;
import com.journeyapps.barcodescanner.DefaultDecoderFactory;
import java.util.List;
import java.util.UUID;

/** 在本机显示和扫描相册码，关闭面板时释放相机和包含凭据的图片。 */
final class AlbumQr {
    static final int CAMERA = 723;
    private final Gallery g;
    private AppSheet sheet;
    private boolean saving;

    AlbumQr(Gallery gallery) {
        g = gallery;
    }

    void close() {
        if (sheet != null) sheet.dismiss();
        sheet = null;
    }

    private AppSheet open() {
        close();
        sheet = g.sheet();
        sheet.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        return sheet;
    }

    // 相册菜单已经完成解锁，点分享后直接出码。
    void share(String key) {
        var dialog = open();
        var body = dialog.body(g.title(key));
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        var image = new ImageView(g);
        image.setAdjustViewBounds(true);
        image.setMaxWidth(g.dp(360));
        // 横屏时给标题和密码提示留出空间，保证二维码四角同时可见。
        int height = g.getWindowManager().getCurrentWindowMetrics().getBounds().height();
        image.setMaxHeight(Math.max(g.dp(144), height * 9 / 10 - g.dp(148)));
        image.setContentDescription(tr(R.string.qr_share));
        body.addView(image, -2, -2);
        var note = g.label(tr(R.string.ui_loading), 14, false);
        note.setGravity(Gravity.CENTER);
        g.pad(note, 16, 10);
        body.addView(note, -1, -2);
        dialog.setOnDismissListener(d -> {
            image.setImageDrawable(null);
            if (sheet == dialog) sheet = null;
        });
        dialog.present(body, true);
        String data = g.prefs.getString(key, null);
        String name = g.title(key);
        int depth = ScanRange.saved(g, key);
        boolean privateKey = NetworkLogin.usesKey(g, key);
        g.io.execute(() -> {
            var login = privateKey ? null : NetworkLogin.read(g, key, data);
            if (!privateKey && login == null && g.prefs.contains(AlbumPasswords.slot(key))) {
                g.runOnUiThread(() -> note.setText(tr(R.string.ui_enter_password_again)));
                return;
            }
            try {
                String password = login == null ? null : login.password;
                var code = new AlbumCode(name, data, depth, password, privateKey);
                var bitmap = bitmap(code.encode());
                g.runOnUiThread(() -> {
                    if (sheet != dialog || !dialog.isShowing() || !g.foreground()) return;
                    image.setImageBitmap(bitmap);
                    note.setText(tr(privateKey ? R.string.qr_key : password == null || password.isEmpty()
                            ? R.string.qr_hint : R.string.qr_password));
                });
            } catch (Exception invalid) {
                g.runOnUiThread(() -> note.setText(tr(R.string.qr_too_large)));
            }
        });
    }

    private static Bitmap bitmap(String text) throws Exception {
        var matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 960, 960);
        int size = matrix.getWidth();
        var bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565);
        int[] line = new int[size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) line[x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
            bitmap.setPixels(line, 0, size, 0, y, size, 1);
        }
        return bitmap;
    }

    void scan() {
        if (saving || !g.foreground()) return;
        if (g.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            g.requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
            return;
        }
        var dialog = open();
        var body = dialog.body(tr(R.string.qr_scan));
        var camera = new BarcodeView(g);
        camera.setDecoderFactory(new DefaultDecoderFactory(List.of(BarcodeFormat.QR_CODE)));
        camera.addStateListener(new CameraPreview.StateListener() {
            public void previewSized() {}
            public void previewStarted() {}
            public void previewStopped() {}
            public void cameraClosed() {}
            public void cameraError(Exception error) {
                if (sheet != dialog) return;
                close();
                g.toast(tr(R.string.qr_camera));
            }
        });
        int height = g.getWindowManager().getCurrentWindowMetrics().getBounds().height();
        body.addView(camera, -1, Math.min(g.dp(420), height * 3 / 5));
        dialog.setOnDismissListener(d -> {
            camera.pause();
            if (sheet == dialog) sheet = null;
        });
        dialog.present(body, false);
        camera.decodeSingle(result -> {
            if (sheet != dialog || !dialog.isShowing() || !g.foreground()) return;
            close();
            save(result.getText());
        });
        camera.resume();
    }

    // 使用新标识绑定本机密钥，不复用同名相册的凭据、缓存和备份目标。
    private void save(String text) {
        saving = true;
        g.io.execute(() -> {
            String key = "net:" + UUID.randomUUID();
            AlbumCode code;
            try {
                code = AlbumCode.decode(text);
            } catch (Exception invalid) {
                failed(R.string.qr_invalid);
                return;
            }
            try {
                String sealed = code.password() == null ? null : AlbumPasswords.seal(key, code.data(), code.password());
                g.runOnUiThread(() -> {
                    saving = false;
                    if (g.isDestroyed() || g.isFinishing()) return;
                    String name = code.name();
                    for (int i = 2; g.networkNameTaken(name, null); i++) name = code.name() + " (" + i + ")";
                    var edit = g.prefs.edit().putString(key, code.data()).putString("albumDefault:" + key, name)
                            .putInt(DirectoryScan.preference(key), code.depth());
                    if (code.privateKey()) NetworkLogin.requireKey(edit, key);
                    else if (sealed != null) edit.putString(AlbumPasswords.slot(key), sealed);
                    edit.apply();
                    g.navigate(true);
                    g.toast(tr(R.string.qr_added, name));
                });
            } catch (Exception unavailable) {
                failed(R.string.ui_cannot_save_credentials_securely);
            }
        });
    }

    private void failed(int message) {
        g.runOnUiThread(() -> {
            saving = false;
            if (g.foreground()) g.toast(tr(message));
        });
    }
}
