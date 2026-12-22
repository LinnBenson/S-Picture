package io.todu.spicture;

import android.content.Context;
import android.content.SharedPreferences;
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
    private static AddressRoutes instance;
    private final SharedPreferences history;
    private boolean started;

    // 页面与后台任务共用选址结果，不持有 Activity。空闲探测线程由线程池自动回收。
    static synchronized AddressRoutes shared(Context context) {
        if (instance == null) instance = new AddressRoutes(context.getApplicationContext());
        return instance;
    }

    private AddressRoutes(Context context) {
        history = context.getSharedPreferences("networkRoutes", Context.MODE_PRIVATE);
        workers.allowCoreThreadTimeOut(true);
    }

    synchronized void start(Gallery g) {
        if (started) return;
        started = true;
        g.io.execute(() -> {
            for (var album : SavedConnection.destinations(g)) prepare(album.endpoints());
        });
    }

    private synchronized void prepare(List<Endpoint> list) {
        if (list.size() < 2 || selected.containsKey(list)) return;
        startup.computeIfAbsent(list, Scan::new);
    }

    // 只保存成功地址在当前配置中的序号，地址增删、排序或端口变化后自动失效。
    private String slot(List<Endpoint> list) {
        return ThumbnailStore.hash(list.toString());
    }

    synchronized void forget(List<Endpoint> list) {
        if (list.size() < 2) return;
        startup.remove(list);
        selected.remove(list);
        history.edit().remove(slot(list)).apply();
    }

    Endpoint preferred(List<Endpoint> list) throws InterruptedException {
        if (list.size() == 1) return list.get(0);
        Scan scan;
        synchronized (this) {
            Endpoint known = selected.get(list);
            if (known != null) return known;
            scan = startup.get(list);
        }
        // 不持锁等待探测。后台独立启动或启动探测均失败时直接尝试上次成功的地址。
        Endpoint first = scan == null ? null : scan.first();
        synchronized (this) {
            Endpoint known = selected.get(list);
            if (known != null) return known;
            if (first != null && startup.get(list) == scan) return first;
            int index = history.getInt(slot(list), 0);
            return list.get(index >= 0 && index < list.size() ? index : 0);
        }
    }

    synchronized void remember(List<Endpoint> list, Endpoint address) {
        if (list.size() < 2) return;
        startup.remove(list);
        if (address.equals(selected.put(list, address))) return;
        history.edit().putInt(slot(list), list.indexOf(address)).apply();
    }

    synchronized Scan alternatives(List<Endpoint> list, Endpoint failed) {
        var remaining = new ArrayList<>(list);
        remaining.remove(failed);
        // 同时打开相册和备份时，同一地址故障只触发一轮探测。
        selected.remove(list, failed);
        Scan scan = startup.get(list);
        if (scan != null && scan.list.equals(remaining) && SystemClock.elapsedRealtime() < scan.deadline)
            return scan;
        scan = new Scan(remaining);
        startup.put(list, scan);
        return scan;
    }

    // 手动测试独立于启动和故障切换，不读写已选地址。分批给长列表中的每组留足探测时间。
    boolean[] test(List<Endpoint> items) throws InterruptedException {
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
