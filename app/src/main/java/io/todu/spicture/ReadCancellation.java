package io.todu.spicture;

import com.jcraft.jsch.ChannelSftp;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import jcifs.smb.SmbRandomAccessFile;

/** 取消只作用于当前读取独占的资源，不断开相册会话。 */
final class ReadCancellation implements BooleanSupplier {
    // 关闭网络文件本身可能阻塞，不能排在图片解码、复制等长任务之后。
    private static final ThreadPoolExecutor CLOSER = new ThreadPoolExecutor(
            2, 2, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            task -> new Thread(task, "NetworkClose"));

    static {
        CLOSER.allowCoreThreadTimeOut(true);
    }

    // 空闲文件不再参与读取，交给独立关闭队列，避免页面销毁时被普通任务队列丢弃。
    static void closeIdle(RemoteSource source) {
        CLOSER.execute(() -> {
            try {
                source.close();
            } catch (java.io.IOException ignored) {
                // 会话可能已断开。
            }
        });
    }

    static void closeAsync(Runnable close) {
        CLOSER.execute(close);
    }

    private final BooleanSupplier stopped;
    private ChannelSftp channel;
    private SmbRandomAccessFile file;
    private okhttp3.Call request;
    private boolean closing;
    VideoStartup startup;

    ReadCancellation(BooleanSupplier stopped) {
        this.stopped = stopped;
    }

    @Override
    public boolean getAsBoolean() {
        return stopped.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    synchronized void opened(SmbRandomAccessFile value) {
        file = value;
        closing = false;
    }

    synchronized void opened(ChannelSftp value) {
        channel = value;
        closing = false;
    }

    synchronized void opened(okhttp3.Call call) {
        request = call;
        if (getAsBoolean()) call.cancel();
    }

    synchronized void released() {
        request = null;
        file = null;
        channel = null;
    }

    synchronized void abort() {
        if (request != null) request.cancel();
        if (closing || (channel == null && file == null)) return;
        closing = true;
        ChannelSftp active = channel;
        var handle = file;
        CLOSER.execute(() -> {
            synchronized (this) {
                if (active != channel || handle != file) return;
            }
            if (active != null) active.disconnect();
            if (handle != null) {
                try {
                    handle.close();
                } catch (java.io.IOException ignored) {
                    // 读取线程退出时仍会释放文件。
                }
            }
        });
    }
}
