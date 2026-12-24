package io.todu.spicture;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

/** 学习值仅用于自动档起步。同一相册按实际端点和传输环境隔离，不记录网络名称和凭据。 */
final class NetworkLearning {
    private static final long LIFETIME = 14L * 86400000;
    private final SharedPreferences prefs;
    private final String slot, album, configuration;
    private final Context app;
    private final int transport;
    private final int[] initial;
    // 移除后即便立刻重建同名相册，旧会话也不能回写。不同相册互不影响。
    private static final java.util.Map<String, Object> epochs = new java.util.HashMap<>();
    private final Object epoch;

    static synchronized Object token(String key) {
        return epochs.computeIfAbsent(key, k -> new Object());
    }

    private static String prefix(String key) {
        return ThumbnailStore.hash(key) + ".";
    }

    private static SharedPreferences store(Context app) {
        return app.getSharedPreferences("transfer-hints", Context.MODE_PRIVATE);
    }

    static synchronized void forget(Context context, String key) {
        epochs.remove(key);
        String prefix = prefix(key);
        var prefs = store(context);
        var edit = prefs.edit();
        for (String name : prefs.getAll().keySet()) if (name.startsWith(prefix)) edit.remove(name);
        edit.apply();
    }

    private static int environment(Context context) {
        try {
            var manager = context.getSystemService(ConnectivityManager.class);
            var network = manager.getNetworkCapabilities(manager.getActiveNetwork());
            if (network == null) return 0;
            int mask = 0;
            for (int type : new int[]{NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR,
                    NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_VPN})
                if (network.hasTransport(type)) mask |= 1 << type;
            return mask;
        } catch (RuntimeException unavailable) {
            return 0;
        }
    }

    NetworkLearning(Context context, String key, Object token, Endpoint endpoint, boolean ssh, Server server) {
        app = context.getApplicationContext();
        album = key;
        prefs = store(app);
        transport = environment(app);
        slot = prefix(key) + ThumbnailStore.hash(ssh + "|" + endpoint + "|" + transport);
        epoch = token;
        configuration = Backup.prefs(app).getString(key, null);
        initial = read();
        server.uploadHint = initial[0];
        server.downloadHint = initial[1];
        server.davHint = Math.min(4, initial[6]);
        server.previewRate.restore(initial[2]);
        server.sftpWindow.restore(initial[3], initial[4], initial[5]);
    }

    private int[] read() {
        String saved = prefs.getString(slot, "");
        if (transport != 0 && !saved.isEmpty()) {
            try {
                String[] fields = saved.split(",");
                long age = System.currentTimeMillis() - Long.parseLong(fields[0]);
                if (age >= 0 && age < LIFETIME && fields.length == 8) {
                    int[] values = new int[7];
                    for (int i = 0; i < values.length; i++)
                        values[i] = Math.max(0, Math.min(64, Integer.parseInt(fields[i + 1])));
                    return values;
                }
            } catch (NumberFormatException invalid) {
                // 无效记录不应影响连接。
            }
        }
        if (transport != 0 && !saved.isEmpty()) prefs.edit().remove(slot).apply();
        return new int[7];
    }

    // 会话结束才合并有变化的字段，避免后台备份覆盖浏览时新学到的参数。
    void save(Server server) {
        if (transport == 0 || configuration == null) return;
        int[] values = {server.uploadHint, server.downloadHint, server.previewRate.learned(),
                server.sftpWindow.paired.learned(), server.sftpWindow.medium.learned(), server.sftpWindow.large.learned(),
                server.davHint};
        boolean changed = false;
        for (int i = 0; i < values.length; i++)
            if (values[i] > 0 && values[i] != initial[i]) changed = true;
        if (!changed || environment(app) != transport) return;
        synchronized (NetworkLearning.class) {
            if (epoch != epochs.get(album) || !configuration.equals(Backup.prefs(app).getString(album, null))) return;
            int[] merged = read();
            StringBuilder data = new StringBuilder().append(System.currentTimeMillis());
            for (int i = 0; i < values.length; i++)
                data.append(',').append(values[i] > 0 && values[i] != initial[i] ? values[i] : merged[i]);
            prefs.edit().putString(slot, data.toString()).apply();
        }
    }
}
