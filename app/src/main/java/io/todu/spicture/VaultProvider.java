package io.todu.spicture;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.os.storage.StorageManager;
import android.system.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.util.*;

/** 只给当前已解锁页面提供只读文件描述符，视频拖动时按需解密对应片段。 */
public final class VaultProvider extends ContentProvider {
    private static volatile Map<Uri, Media> active = Map.of();
    private static final String AUTHORITY = "io.todu.spicture.vault";

    static Uri uri() {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(UUID.randomUUID().toString()).build();
    }

    static void unlock(List<Media> items) {
        var entries = new HashMap<Uri, Media>();
        for (Media item : items) entries.put(item.uri, item);
        active = entries;
    }

    static void lock() { active = Map.of(); }

    private static final class Worker {
        static final Handler handler;
        static {
            var thread = new HandlerThread("VaultRead");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        Media item = active.get(uri);
        return item == null ? null : item.mime;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Media item = active.get(uri);
        if (item == null || !"r".equals(mode) || Binder.getCallingUid() != android.os.Process.myUid())
            throw new FileNotFoundException();
        return descriptor(getContext(), item.vault, item.vault.data(), item.size,
                () -> active.get(uri) == item);
    }

    // 导入和补读尺寸时仅在进程内使用描述符，不向相册会话发布临时 URI。
    static ParcelFileDescriptor descriptor(Context context, VaultStore.Entry entry, File content,
            long length, java.util.function.BooleanSupplier allowed) throws FileNotFoundException {
        var callback = new ProxyFileDescriptorCallback() {
            private SeekableByteChannel channel;
            @Override public long onGetSize() { return length; }

            @Override public int onRead(long offset, int size, byte[] data) throws ErrnoException {
                if (!allowed.getAsBoolean()) throw new ErrnoException("read", OsConstants.EACCES);
                if (offset >= length) return 0;
                try {
                    if (channel == null) {
                        var file = new FileInputStream(content);
                        try {
                            channel = entry.cipher().newSeekableDecryptingChannel(
                                    file.getChannel(), entry.binding());
                        } catch (Exception failure) {
                            file.close();
                            throw failure;
                        }
                    }
                    channel.position(offset);
                    var buffer = ByteBuffer.wrap(data, 0, (int) Math.min(size, length - offset));
                    while (buffer.hasRemaining())
                        if (channel.read(buffer) <= 0) throw new EOFException();
                    return buffer.position();
                } catch (Exception failure) {
                    throw new ErrnoException("read", OsConstants.EIO);
                }
            }

            @Override public void onRelease() {
                try {
                    if (channel != null) channel.close();
                } catch (IOException ignored) {
                    // 描述符已由系统回收。
                }
            }
        };
        try {
            return context.getSystemService(StorageManager.class).openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY, callback, Worker.handler);
        } catch (IOException failure) {
            throw new FileNotFoundException();
        }
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
