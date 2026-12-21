package io.todu.spicture;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.provider.Settings;
import android.widget.TextView;

/** 媒体管理授权仅免除系统确认，文件操作仍由原有 MediaStore 请求执行。 */
final class MediaManagement {
    static final int SETTINGS = 74;
    static final int LOCATION = 75;
    static final int REVIEW = 76;

    private static boolean enabled(Gallery g) {
        return Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(g);
    }

    // 媒体管理授权会免除系统的回收站确认，此时由应用在提交前询问一次。
    static void confirmTrash(Gallery g, java.util.List<Media> items, Runnable submit) {
        if (!enabled(g)) {
            submit.run();
            return;
        }
        String target = items.size() == 1
                ? (items.get(0).video() ? "此视频" : "此照片")
                : "选中的 " + items.size() + " 项";
        g.prompt("移入回收站？", g.label(target + "可在“已删除”中恢复。", 16, false),
                "移入回收站", () -> {
                    submit.run();
                    return true;
                }, null);
    }

    private static boolean originalAllowed(Gallery g) {
        return g.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    static void refresh(Gallery g) {
        if (Build.VERSION.SDK_INT < 31) return;
        TextView status = g.root.findViewWithTag(MediaManagement.class);
        if (status == null) return;
        if (!enabled(g)) status.setText("未授权");
        else if (!g.allowed()) status.setText("需媒体访问权限");
        else status.setText(originalAllowed(g) ? "已授权" : "需补充授权");
    }

    static void open(Gallery g) {
        if (Build.VERSION.SDK_INT < 31) return;
        if (!g.allowed()) {
            g.manageMedia();
            return;
        }
        if (enabled(g) && !originalAllowed(g)) {
            g.choose("媒体管理权限", new String[]{"允许读取照片位置信息", "管理系统授权"},
                    g.menuIcons(R.drawable.ic_location, R.drawable.ic_settings),
                    index -> {
                        if (index == 0) {
                            if (!g.prefs.getBoolean("askedMediaLocation", false)
                                    || g.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_MEDIA_LOCATION))
                                requestLocation(g);
                            else g.appSettings();
                        } else settings(g);
                    });
            return;
        }
        settings(g);
    }

    private static void settings(Gallery g) {
        if (Build.VERSION.SDK_INT < 31) return;
        Intent intent = new Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA,
                Uri.fromParts("package", g.getPackageName(), null));
        try {
            g.startActivityForResult(intent, enabled(g) ? REVIEW : SETTINGS);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            g.toast("请在“特殊应用权限”中开启媒体管理");
        }
    }

    // 特殊权限页不保证返回 RESULT_OK，按系统实际授权结果判断。
    static void returned(Gallery g) {
        refresh(g);
        if (enabled(g) && g.allowed() && !originalAllowed(g)) requestLocation(g);
    }

    private static void requestLocation(Gallery g) {
        // 写请求免确认需要访问照片内的定位字段，不申请设备实时定位。
        g.prefs.edit().putBoolean("askedMediaLocation", true).apply();
        g.requestPermissions(new String[]{Manifest.permission.ACCESS_MEDIA_LOCATION}, LOCATION);
    }
}
