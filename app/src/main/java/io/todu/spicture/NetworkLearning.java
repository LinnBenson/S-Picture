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
    private final String transport;
    private final String[] initial;
    private static long lastCleanup;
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

    // 使用本地网络路由与 DNS 的摘要区分常用网络。不访问 Wi-Fi 名称，也不申请位置权限。
    static String environment(Context context) {
        try {
            var manager = context.getSystemService(ConnectivityManager.class);
            var active = manager.getActiveNetwork();
            var network = manager.getNetworkCapabilities(active);
            if (network == null) return null;
            int mask = 0;
            for (int type : new int[]{NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR,
                    NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_VPN})
                if (network.hasTransport(type)) mask |= 1 << type;
            if (mask == 0) return null;
            var links = manager.getLinkProperties(active);
            if (links == null) return null;
            var routes = new java.util.TreeSet<String>();
            for (var route : links.getRoutes()) {
                if (route.isDefaultRoute()) routes.add("g" + route.getGateway());
                else if (route.getDestination().getAddress() instanceof java.net.Inet4Address
                        && route.getDestination().getPrefixLength() < 32)
                    routes.add("r" + route.getDestination());
            }
            for (var dns : links.getDnsServers()) routes.add("d" + dns.getHostAddress());
            return ThumbnailStore.hash(mask + "|" + routes);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static boolean valid(String value, long now) {
        if (!value.startsWith("v2,")) return false;
        try {
            int end = value.indexOf(',', 3);
            if (end < 0) return false;
            long age = now - Long.parseLong(value.substring(3, end));
            return age >= 0 && age < LIFETIME;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    // 只在建立连接时按日清理，已从优选列表移除的地址也能回收。
    private static synchronized void prune(SharedPreferences prefs) {
        long now = System.currentTimeMillis();
        if (now >= lastCleanup && now - lastCleanup < 86400000L) return;
        lastCleanup = now;
        var edit = prefs.edit();
        for (var entry : prefs.getAll().entrySet()) {
            if (!(entry.getValue() instanceof String data) || !valid(data, now)) edit.remove(entry.getKey());
        }
        edit.apply();
    }

    NetworkLearning(Context context, String key, Object token, Endpoint endpoint, boolean ssh, Server server) {
        app = context.getApplicationContext();
        album = key;
        prefs = store(app);
        prune(prefs);
        transport = environment(app);
        slot = prefix(key) + ThumbnailStore.hash(ssh + "|" + endpoint + "|" + transport);
        epoch = token;
        configuration = Backup.prefs(app).getString(key, null);
        String[] fields = read();
        server.uploadHint = number(fields[0], 16);
        server.downloadHint = number(fields[1], 15);
        server.previewRate.restore(number(fields[2], 6));
        server.sftpWindow.restore(fields[3], fields[4], fields[5]);
        server.davHint = number(fields[6], 4);
        server.batchUploadHint = number(fields[7], 16);
        server.batchDownloadHint = number(fields[8], 15);
        server.metadataWindow.restore(fields[9]);
        server.uploadFiles.restoreFiles(fields[10], ssh || server.dav != null);
        server.downloadFiles.restoreFiles(fields[11], false);
        server.davDownload.restore(fields[12]);
        initial = snapshot(server);
    }

    private static int number(String field, int max) {
        try {
            int value = Integer.parseInt(field);
            return value >= 0 && value <= max ? value : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private String[] read() {
        String saved = prefs.getString(slot, "");
        if (transport != null && valid(saved, System.currentTimeMillis())) {
            String[] fields = saved.split(",", -1);
            if (fields.length == 15) return java.util.Arrays.copyOfRange(fields, 2, 15);
        }
        String[] empty = new String[13];
        java.util.Arrays.fill(empty, "0");
        return empty;
    }

    private static String[] snapshot(Server server) {
        return new String[]{"" + server.uploadHint, "" + server.downloadHint, "" + server.previewRate.learned(),
                server.sftpWindow.paired.state(), server.sftpWindow.medium.state(), server.sftpWindow.large.state(),
                "" + server.davHint, "" + server.batchUploadHint, "" + server.batchDownloadHint,
                server.metadataWindow.state(), server.uploadFiles.fileState(), server.downloadFiles.fileState(),
                server.davDownload.state()};
    }

    // 只写入本次实际变化的字段，保留其他会话独立取得的样本。
    void save(Server server) {
        if (transport == null || configuration == null) return;
        String[] values = snapshot(server);
        if (java.util.Arrays.equals(initial, values) || !transport.equals(environment(app))) return;
        synchronized (NetworkLearning.class) {
            if (epoch != epochs.get(album) || !configuration.equals(Backup.prefs(app).getString(album, null))) return;
            String[] merged = read();
            for (int i = 0; i < values.length; i++)
                if (!values[i].equals(initial[i])) merged[i] = values[i];
            prefs.edit().putString(slot, "v2," + System.currentTimeMillis() + "," + String.join(",", merged)).apply();
        }
    }
}
