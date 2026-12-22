package io.todu.spicture;

import android.os.SystemClock;
import java.io.EOFException;
import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** 启动时预选一次。只有打开相册失败才重新探测，正在使用的会话始终固定在原地址。 */
final class AddressRoutes {
    private static final int SCAN_MS = 1500;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(6, 6, 5, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> new Thread(task, "AddressProbe"));
    private final Map<List<Endpoint>, Scan> startup = new HashMap<>();
    private final Map<List<Endpoint>, Endpoint> selected = new HashMap<>();
    private boolean closed;

    AddressRoutes(Gallery g) {
        workers.allowCoreThreadTimeOut(true);
        g.io.execute(() -> {
            for (var album : SavedConnection.destinations(g)) prepare(album.endpoints());
        });
    }

    private synchronized void prepare(List<Endpoint> list) {
        if (closed || list.size() < 2 || selected.containsKey(list)) return;
        startup.computeIfAbsent(list, Scan::new);
    }

    synchronized void forget(List<Endpoint> list) {
        startup.remove(list);
        selected.remove(list);
    }

    synchronized void close() {
        closed = true;
        startup.clear();
        selected.clear();
        workers.shutdownNow();
    }

    // 启动时网络尚未就绪也允许正常打开首地址；配置表单不额外触发后台扫描。
    Endpoint preferred(List<Endpoint> list) throws InterruptedException {
        Scan scan;
        synchronized (this) {
            Endpoint known = selected.get(list);
            if (known != null) return known;
            scan = startup.get(list);
        }
        if (scan == null) return list.get(0);
        var first = scan.first();
        return first == null ? list.get(0) : first;
    }

    synchronized void remember(List<Endpoint> list, Endpoint address) {
        if (closed || list.size() < 2) return;
        startup.remove(list);
        selected.put(list, address);
    }

    synchronized Scan alternatives(List<Endpoint> list, Endpoint failed) throws IOException {
        if (closed) throw new IOException("连接已关闭");
        var remaining = new ArrayList<>(list);
        remaining.remove(failed);
        return new Scan(remaining);
    }

    // 手动测试独立于启动和故障切换，不读写已选地址。分批给长列表中的每组留足探测时间。
    boolean[] test(List<Endpoint> items) throws InterruptedException {
        boolean[] results = new boolean[items.size()];
        int width = workers.getMaximumPoolSize();
        for (int start = 0; start < items.size(); start += width) {
            Scan scan;
            synchronized (this) {
                if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedException();
                scan = new Scan(items.subList(start, Math.min(start + width, items.size())));
            }
            for (int i = 0; i < scan.size(); i++) results[start + i] = scan.available(i);
        }
        return results;
    }

    // 不因登录、证书、指纹或目录权限错误向其他服务器重发凭据。
    static boolean unreachable(Exception error) {
        if (Thread.currentThread().isInterrupted()) return false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof javax.net.ssl.SSLException || cause instanceof jcifs.smb.SmbAuthException
                    || cause instanceof SecurityException) return false;
            if (cause instanceof WebDav.Failure f)
                return f.status == 408 || f.status == 502 || f.status == 503 || f.status == 504;
            if (cause instanceof UnknownHostException || cause instanceof SocketException
                    || cause instanceof SocketTimeoutException || cause instanceof EOFException
                    || cause instanceof jcifs.util.transport.ConnectionTimeoutException
                    || cause instanceof jcifs.util.transport.RequestTimeoutException) return true;
            if (cause instanceof jcifs.smb.SmbException smb
                    && smb.getNtStatus() == jcifs.smb.NtStatus.NT_STATUS_CONNECTION_REFUSED) return true;
        }
        return false;
    }

    // 每轮只探测一次。按配置顺序等待，所有端口共用超时，避免慢地址逐个叠加。
    final class Scan {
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

        // 前面的地址已经可用时，不等后面的慢连接超时。
        Endpoint first() throws InterruptedException {
            for (int i = 0; i < list.size(); i++) if (available(i)) return list.get(i);
            return null;
        }

        int size() { return list.size(); }

        Endpoint candidate(int index) throws InterruptedException {
            return available(index) ? list.get(index) : null;
        }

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
