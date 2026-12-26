package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** 公开副本独立于加密相册。只清理已登记的媒体记录，绝不按目录批量删除。 */
public final class VaultReadCopy extends BroadcastReceiver {
    static final String PATH = MediaDestination.BASE + "Encrypted Photo Album/";
    static final String PREFIX = "SP-Temp-";
    private static final long MINUTE = 60_000;
    private static final Uri IMAGES = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final Set<String> writing = ConcurrentHashMap.newKeySet();
    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private static ScheduledFuture<?> timer;

    static void offer(Gallery g, Media item) {
        String title = tr(R.string.vault_read_minute);
        g.prompt(title, g.label(tr(R.string.vault_read_note), 16, false), tr(R.string.vault_read_confirm), () -> {
            if (g.vault.open() && g.security.enabled() && g.viewer != null && g.viewer.m == item)
                g.io.execute(() -> copy(g, item));
            return true;
        }, null);
    }

    private static SharedPreferences records(Context context) {
        return context.getSharedPreferences("vaultReadCopies", Context.MODE_PRIVATE);
    }

    private static void copy(Gallery g, Media item) {
        Context app = g.getApplicationContext();
        ContentResolver resolver = app.getContentResolver();
        String key = null;
        Uri dest = null;
        boolean published = false;
        try (var input = resolver.openInputStream(item.uri)) {
            if (input == null || item.size <= 0) throw new IOException();
            String token = PREFIX + UUID.randomUUID();
            int dot = item.name.lastIndexOf('.');
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, PATH);
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, token + (dot > 0 ? item.name.substring(dot) : ""));
            values.put(MediaStore.MediaColumns.MIME_TYPE, item.mime);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            dest = resolver.insert(IMAGES, values);
            if (dest == null) throw new IOException();

            // 写出第一个明文字节前落盘。进程中断后，未发布的半成品也能被识别。
            key = ContentUris.parseId(dest) + ":" + token;
            writing.add(key);
            if (!records(app).edit().putLong(key, 0).commit()) throw new IOException();
            try (var out = resolver.openOutputStream(dest, "w")) {
                if (out == null || FileUtils.copy(input, out) != item.size) throw new IOException();
            }
            if (resolver.getType(item.uri) == null) throw new IOException();
            long deadline = System.currentTimeMillis() + MINUTE;
            if (!records(app).edit().putLong(key, deadline).commit()) throw new IOException();
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(dest, values, null, null) != 1) throw new IOException();
            published = true;
        } catch (IOException | RuntimeException failed) {
            if (!published && dest != null) {
                try {
                    resolver.delete(dest, null, null);
                } catch (RuntimeException ignored) {
                    // 保留记录，交给后台清理重试。
                }
            }
        } finally {
            if (key != null) {
                writing.remove(key);
                check(app);
            }
        }
        int message = published ? R.string.vault_read_ready : R.string.ui_could_not_create_copy;
        g.runOnUiThread(() -> {
            if (!g.isDestroyed()) g.toast(tr(message));
        });
    }

    static void check(Context app) {
        worker.execute(() -> sweep(app));
    }

    @Override public void onReceive(Context context, Intent intent) {
        PendingResult result = goAsync();
        Context app = context.getApplicationContext();
        worker.execute(() -> {
            try {
                sweep(app);
            } finally {
                result.finish();
            }
        });
    }

    // 进程内计时负责正常到期，系统闹钟负责进程回收后的唤醒。仅保留最近一次到期任务。
    private static void sweep(Context app) {
        SharedPreferences prefs = records(app);
        long next = Long.MAX_VALUE;
        long now = System.currentTimeMillis();
        for (var entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (writing.contains(key)) continue;
            long deadline = prefs.getLong(key, 0);
            if (deadline > now && deadline - now <= MINUTE) {
                next = Math.min(next, deadline);
            } else if (remove(app, key)) {
                prefs.edit().remove(key).apply();
            } else {
                next = Math.min(next, now + 15_000);
            }
        }
        if (timer == null && next == Long.MAX_VALUE) return;
        if (timer != null) timer.cancel(false);
        AlarmManager alarms = app.getSystemService(AlarmManager.class);
        var alarm = PendingIntent.getBroadcast(app, 0, new Intent(app, VaultReadCopy.class),
                PendingIntent.FLAG_IMMUTABLE);
        if (next == Long.MAX_VALUE) {
            timer = null;
            alarms.cancel(alarm);
            return;
        }
        long delay = Math.max(0, next - System.currentTimeMillis());
        timer = worker.schedule(() -> sweep(app), delay, TimeUnit.MILLISECONDS);
        long when = SystemClock.elapsedRealtime() + delay;
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, alarm);
    }

    // 同时核对目录、归属和随机文件名，防止媒体库重建后编号被其他照片复用。
    private static boolean remove(Context app, String key) {
        if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) return false;
        int split = key.indexOf(':');
        String token = key.substring(split + 1);
        ContentResolver resolver = app.getContentResolver();
        Bundle args = new Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "relative_path = ? AND _id = ?");
        args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{PATH, key.substring(0, split)});
        try (var row = resolver.query(IMAGES, new String[]{"_id", "owner_package_name", "_display_name"},
                args, null)) {
            if (row == null) return false;
            while (row.moveToNext()) {
                String name = row.getString(2);
                if (!app.getPackageName().equals(row.getString(1))) continue;
                // 系统会给待发布和回收站文件附加状态前缀。
                if (!name.matches("(?:[.](?:pending|trashed)-[0-9]+-)?" + token + "(?:[.][^.]+)?")) continue;
                Uri uri = ContentUris.withAppendedId(IMAGES, row.getLong(0));
                if (resolver.delete(uri, null, null) == 0) return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
