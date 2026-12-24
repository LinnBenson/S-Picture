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

/** 启动时按配置顺序预选并缓存首个可达地址，只有手动测试才并行检查全部地址。 */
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
                    route(g, list).select(Set.of(), false);
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    static Route route(Context context, List<Endpoint> list) {
        return routes.computeIfAbsent(list, key -> new Route(key,
                context.getSharedPreferences("networkRoutes", Context.MODE_PRIVATE)));
    }

    static void forget(List<Endpoint> list) {
        routes.remove(list);
    }

    // 同组相册和备份共享一次选址。只锁当前地址组，其他相册和主线程无需等待。
    static final class Route {
        private final List<Endpoint> list;
        private final SharedPreferences history;
        private final String slot;
        private int checked = -1;
        private Endpoint selected;
        private long retryAfter;

        Route(List<Endpoint> list, SharedPreferences history) {
            this.list = List.copyOf(list);
            this.history = history;
            // 只保存序号。地址、端口、根路径或顺序变化后，旧序号不能套用到新配置。
            slot = "root:" + ThumbnailStore.hash(list.toString());
        }

        // 端口可达不代表能登录。只有实际读到根目录后才更新后台首选地址。
        synchronized void succeeded(Endpoint address) {
            int index = list.indexOf(address);
            if (index >= 0 && history.getInt(slot, -1) != index)
                history.edit().putInt(slot, index).apply();
        }

        Endpoint select(Set<Endpoint> failed, boolean backup) throws InterruptedException {
            // 有成功记录时直接建立备份连接，不必等待前台的优先级预检查。
            if (backup && failed.isEmpty()) {
                int index = history.getInt(slot, -1);
                if (index >= 0 && index < list.size()) return list.get(index);
            }
            return preferred(failed);
        }

        private synchronized Endpoint preferred(Set<Endpoint> failed) throws InterruptedException {
            if (checked == launch) {
                if (selected != null && !failed.contains(selected)) return selected;
                // 同时到达的相册与备份请求也共享本轮全部不可达的结果。
                if (selected == null && failed.isEmpty() && SystemClock.elapsedRealtime() < retryAfter)
                    return null;
            }
            for (var next : list) {
                if (failed.contains(next)) continue;
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (INSTANCE.new Scan(List.of(next)).available(0)) {
                    // 已实际连接失败的地址也算检查过，启动与故障切换重叠时不再重复探测。
                    checked = launch;
                    retryAfter = 0;
                    return selected = next;
                }
            }
            checked = launch;
            selected = null;
            retryAfter = SystemClock.elapsedRealtime() + SCAN_MS;
            return null;
        }

        synchronized void failed(Endpoint address) {
            if (address.equals(selected)) selected = null;
            int index = history.getInt(slot, -1);
            if (index >= 0 && index < list.size() && address.equals(list.get(index)))
                history.edit().remove(slot).apply();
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
