package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

import java.util.HashSet;
import java.util.Set;

/** 手动补图期间维持前台服务。通知不暴露相册名、服务器地址和文件名。 */
public final class PreviewService extends Service {
    private static final String CHANNEL = "album_previews";
    private static final Set<AlbumPreviews> owners = new HashSet<>();
    private static PreviewService running;
    private static boolean browsing;

    // 多窗口共用前台优先级，避免另一个窗口的整册生成抢占当前播放。
    static void browsing(boolean active) {
        browsing = active;
        for (var owner : Set.copyOf(owners)) owner.browsing(active);
    }

    static boolean begin(Gallery g, AlbumPreviews owner) {
        if (!owners.add(owner)) return true;
        try {
            g.startForegroundService(new Intent(g, PreviewService.class));
            owner.browsing(browsing);
            return true;
        } catch (IllegalStateException | SecurityException unavailable) {
            owners.remove(owner);
            return false;
        }
    }

    static void end(AlbumPreviews owner) {
        owners.remove(owner);
        if (owners.isEmpty() && running != null) running.stopSelf();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        var manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, tr(R.string.ui_generate_thumbnails), NotificationManager.IMPORTANCE_LOW));
        var open = new Intent(this, Gallery.class).addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        var notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_cloud)
                .setContentTitle(tr(R.string.ui_generating_status))
                .setContentText(tr(R.string.ui_hold_the_network_album_to_stop))
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true).build();
        startForeground(41, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        running = this;
        if (owners.isEmpty()) stopSelf(id);
        return START_NOT_STICKY;
    }

    @Override public void onTimeout(int id, int type) {
        for (var owner : Set.copyOf(owners)) owner.stopAll();
        stopSelf();
    }

    @Override public void onDestroy() {
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
