package io.todu.spicture;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;
import java.io.EOFException;
import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** 启动时按配置顺序预选并缓存首个可达地址，按小组并发检查，保留地址顺序。 */
final class AddressRoutes {
    private static final int SCAN_MS = 1500;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(6, 6, 5, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "AddressProbe"));
    private static final AddressRoutes INSTANCE = new AddressRoutes();
    private static final Map<List<Endpoint>, Route> routes = new ConcurrentHashMap<>();
    private static volatile int launch;

    private AddressRoutes() {
        workers.allowCoreThreadTimeOut(true);
    }

    // 启动只更新轮次，不替换路由表。与后台同时选址时，共用同一组正在进行的探测。
    static void start(Gallery g, boolean restoring) {
        if (restoring && launch != 0) return;
        int current = ++launch;
        g.io.execute(() -> {
            var seen = new HashSet<List<Endpoint>>();
            for (var album : SavedConnection.destinations(g)) {
                if (current != launch || Thread.currentThread().isInterrupted()) return;
                var list = album.endpoints();
                if (list.size() < 2 || !seen.add(list)) continue;
                try {
                    route(g, list).select(Set.of());
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    static Route route(Context context, List<Endpoint> list) {
        return routes.computeIfAbsent(list, key -> new Route(context.getApplicationContext(), key,
                context.getSharedPreferences("networkRoutes", Context.MODE_PRIVATE)));
    }

    // 只通知当前挂载的卡片，后台选址不等待界面刷新。
    static final Set<NetworkCaption> captions = new CopyOnWriteArraySet<>();

    private static void changed(List<Endpoint> list) {
        for (var caption : captions) caption.changed(list);
    }

    // 卡片只读本轮快照，不能在主线程等待 DNS 或端口探测。
    static Endpoint cached(List<Endpoint> list) {
        Route route = routes.get(list);
        return route != null && route.checked == launch ? route.selected : null;
    }

    static void forget(List<Endpoint> list) {
        if (routes.remove(list) != null) changed(list);
    }

    // 保存新顺序时，即使以前用过同一排列，也从新首项开始检查。旧会话继续持有原路由。
    static void reordered(Gallery g, List<Endpoint> previous, List<Endpoint> list) {
        forget(previous);
        if (list.size() < 2) return;
        forget(list);
        g.io.execute(() -> {
            Route next = route(g, list);
            try {
                next.refreshOrder();
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
        });
    }

    // 同组相册和备份共享一次选址。只锁当前地址组，其他相册和主线程无需等待。
    static final class Route {
        private final List<Endpoint> list;
        private final SharedPreferences history;
        private final String slot;
        private volatile int checked = -1;
        private volatile Endpoint selected;
        private Endpoint disconnected;
        private long retryAfter;

        private final Context app;
        private String network;

        Route(Context app, List<Endpoint> list, SharedPreferences history) {
            this.app = app;
            this.list = List.copyOf(list);
            this.history = history;
            // 只保存序号。地址、端口、根路径或顺序变化后，旧序号不能套用到新配置。
            slot = "root:" + ThumbnailStore.hash(list.toString());
        }

        private synchronized void refreshOrder() throws InterruptedException {
            // 若打开相册的请求已抢先完成选址，保留它写入的成功记录。
            if (checked != -1) return;
            history.edit().remove(slot).remove(slot + ".net").remove(slot + ".day").apply();
            select(Set.of());
        }

        // 端口可达不代表能登录。只有实际读到根目录后才更新首选地址。
        synchronized void succeeded(Endpoint address) {
            int index = list.indexOf(address);
            if (index < 0 || !address.equals(selected) || network == null) return;
            long day = System.currentTimeMillis() / 86400000L;
            if (history.getInt(slot, -1) != index || !network.equals(history.getString(slot + ".net", null))
                    || history.getLong(slot + ".day", -1) != day)
                history.edit().putInt(slot, index).putString(slot + ".net", network)
                        .putLong(slot + ".day", day).apply();
        }

        synchronized Endpoint select(Set<Endpoint> failed) throws InterruptedException {
            int round = launch;
            String current = NetworkLearning.environment(app);
            if (!Objects.equals(network, current)) {
                network = current;
                checked = -1;
                disconnected = null;
            }
            // 同一网络只复用近期成功读到根目录的地址，其他情况重新按顺序探测。
            long age = System.currentTimeMillis() / 86400000L - history.getLong(slot + ".day", -1);
            if (failed.isEmpty() && checked != round && network != null && age >= 0 && age <= 1
                    && network.equals(history.getString(slot + ".net", null))) {
                int index = history.getInt(slot, -1);
                if (index >= 0 && index < list.size()) {
                    checked = round;
                    selected = list.get(index);
                    changed(list);
                    return selected;
                }
            }
            if (checked == round) {
                if (selected != null && !failed.contains(selected)) return selected;
                // 同时到达的相册与备份请求也共享本轮全部不可达的结果。
                if (selected == null && failed.isEmpty() && SystemClock.elapsedRealtime() < retryAfter)
                    return null;
            }
            // 传输中断后，旧端口可能仍能握手。下次连接先检查其余地址，全部不可达再重试旧端口。
            List<Endpoint> candidates = list;
            if (checked == round && failed.isEmpty() && disconnected != null) {
                candidates = new ArrayList<>(list);
                candidates.remove(disconnected);
                candidates.add(disconnected);
            }
            Endpoint result = null;
            var pending = new ArrayList<>(candidates);
            pending.removeAll(failed);
            for (int start = 0; start < pending.size() && result == null; start += 3) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                var group = pending.subList(start, Math.min(start + 3, pending.size()));
                Scan scan = INSTANCE.new Scan(group);
                for (int i = 0; i < group.size(); i++) {
                    if (scan.available(i)) {
                        result = group.get(i);
                        break;
                    }
                }
            }
            disconnected = null;
            retryAfter = result == null ? SystemClock.elapsedRealtime() + SCAN_MS : 0;
            selected = result;
            // 探测期间可能已重新进入前台，旧结果不能冒充新一轮检查。
            checked = round;
            changed(list);
            return result;
        }

        synchronized void failed(Endpoint address) {
            if (address.equals(selected)) {
                disconnected = address;
                selected = null;
                changed(list);
            }
            int index = history.getInt(slot, -1);
            if (index >= 0 && index < list.size() && address.equals(list.get(index)))
                history.edit().remove(slot).remove(slot + ".net").remove(slot + ".day").apply();
        }
    }

    static boolean[] testAll(List<Endpoint> items) throws InterruptedException {
        return INSTANCE.test(items);
    }

    // 手动测试不改变地址优先级。分批给长列表中的每组留足探测时间。
    private boolean[] test(List<Endpoint> items) throws InterruptedException {
        boolean[] results = new boolean[items.size()];
        int width = workers.getMaximumPoolSize();
        for (int start = 0; start < items.size(); start += width) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            Scan scan = new Scan(items.subList(start, Math.min(start + width, items.size())));
            for (int i = 0; i < scan.size(); i++) results[start + i] = scan.available(i);
        }
        return results;
    }

    // 不因登录、证书、指纹或目录权限错误向其他服务器重发凭据。
    static boolean unreachable(Exception error) {
        if (Thread.currentThread().isInterrupted()) return false;
        boolean network = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof javax.net.ssl.SSLException || cause instanceof jcifs.smb.SmbAuthException
                    || cause instanceof SecurityException || cause instanceof java.nio.file.AccessDeniedException
                    || cause instanceof InterruptedException) return false;
            if (cause instanceof WebDav.Failure f)
                return f.status == 408 || f.status == 502 || f.status == 503 || f.status == 504;
            if (cause instanceof SftpException s) return s.id == 6 || s.id == 7;
            if (cause instanceof JSchException) {
                String message = String.valueOf(cause.getMessage());
                if (message.startsWith("Auth ") || message.contains("HostKey") || message.contains("host key"))
                    return false;
                if (message.equals("timeout: socket is not established")
                        || message.equals("connection is closed by foreign host")) network = true;
            }
            if (cause instanceof UnknownHostException || cause instanceof SocketException
                    || cause instanceof SocketTimeoutException || cause instanceof EOFException
                    || cause instanceof jcifs.util.transport.ConnectionTimeoutException
                    || cause instanceof jcifs.util.transport.RequestTimeoutException) network = true;
            if (cause instanceof jcifs.smb.SmbException smb) {
                switch (smb.getNtStatus()) {
                    case jcifs.smb.NtStatus.NT_STATUS_CONNECTION_REFUSED -> network = true;
                    case jcifs.smb.NtStatus.NT_STATUS_ACCESS_DENIED,
                            jcifs.smb.NtStatus.NT_STATUS_NETWORK_ACCESS_DENIED,
                            jcifs.smb.NtStatus.NT_STATUS_LOGON_FAILURE,
                            jcifs.smb.NtStatus.NT_STATUS_BAD_NETWORK_NAME,
                            jcifs.smb.NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND,
                            jcifs.smb.NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND -> { return false; }
                }
            }
        }
        return network;
    }

    // 单个探测和手动批量测试都限制 DNS 及 TCP 等待时间。
    private final class Scan {
        private final List<Endpoint> list;
        private final List<Future<Boolean>> probes = new ArrayList<>();
        private final long deadline = SystemClock.elapsedRealtime() + SCAN_MS;

        Scan(List<Endpoint> list) {
            this.list = list;
            for (var endpoint : list) probes.add(workers.submit(() -> probe(endpoint)));
        }

        private boolean probe(Endpoint endpoint) {
            try (var socket = new Socket()) {
                if (SystemClock.elapsedRealtime() >= deadline) return false;
                var target = new InetSocketAddress(endpoint.host(), endpoint.port());
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) return false;
                socket.connect(target, (int) Math.min(900, remaining));
                return SystemClock.elapsedRealtime() <= deadline;
            } catch (IOException | SecurityException ignored) {
                return false;
            }
        }

        int size() { return list.size(); }

        private boolean available(int index) throws InterruptedException {
            long left = Math.max(0, deadline - SystemClock.elapsedRealtime());
            try {
                return probes.get(index).get(left, TimeUnit.MILLISECONDS);
            } catch (ExecutionException | TimeoutException | CancellationException unavailable) {
                return false;
            }
        }
    }
}
