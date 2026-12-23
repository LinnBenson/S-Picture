package io.todu.spicture;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.provider.Settings;

/** 所有文件访问由用户单独授权，从系统设置返回时重新读取实际状态。 */
final class FileAccess {
    static String status() {
        return Environment.isExternalStorageManager() ? "已授权" : "未授权";
    }

    static void open(Gallery gallery) {
        try {
            gallery.startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.fromParts("package", gallery.getPackageName(), null)));
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            try {
                gallery.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (ActivityNotFoundException | SecurityException missing) {
                gallery.toast("请在系统设置的特殊应用权限中管理所有文件访问权限");
            }
        }
    }
}
