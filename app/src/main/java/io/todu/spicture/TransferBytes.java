package io.todu.spicture;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.BooleanSupplier;

/** 传输时核对字节数，仅在加密、原片替换等需要内容校验的场景计算摘要。 */
final class TransferBytes {
    private final BooleanSupplier cancelled;
    private TransferPipe pipe;
    private boolean moving;
    private int uploadLanes;

    private int uploadSetting = -1;
    private boolean multiple;

    boolean multiple() { return multiple; }

    // 批量照片共享写入预算，小文件优先沿用文件间并发。
    void smbUpload(int width, int setting) {
        uploadSetting = setting;
        if (size < TransferPipe.PARALLEL_MIN || digest != null) return;
        multiple = width > 1;
        uploadLanes = NetworkConcurrency.smbLanes(setting, width);
    }

    // 回退到本机时从头写入，不能沿用网络管线或上一次写入的摘要。
    TransferBytes restart() {
        return new TransferBytes(size, true, cancelled).report(progress);
    }

    boolean cancelled() {
        return cancelled.getAsBoolean();
    }

    boolean fixedUpload() {
        return uploadSetting > 0;
    }

    SmbSlots.Lease reserveUpload(int fallback) throws InterruptedIOException {
        int setting = uploadSetting < 0 ? fallback : uploadSetting;
        return SmbSlots.uploads.acquire(setting, uploadLanes, cancelled);
    }

    int uploadLanes() {
        return uploadLanes;
    }

    void uploadProgress(long confirmed) {
        if (progress != null) progress.accept((int) (100d * confirmed / size), false);
    }

    // 仅相册普通传输使用双缓冲。加密与原片替换仍沿用摘要校验。
    void network(boolean smb, boolean move, Runnable abort) {
        if (digest != null) throw new IllegalStateException();
        moving = move;
        pipe = new TransferPipe(this, size, smb, abort);
    }

    boolean moving() {
        return moving;
    }

    // 已读完加密文件头，剩余字节直接走现有的双缓冲管线。
    void networkPayload(long remaining, Runnable abort) {
        if (digest != null || remaining <= 0 || remaining > size) throw new IllegalArgumentException();
        pipe = new TransferPipe(this, remaining, false, abort);
    }

    private final long size;
    private final MessageDigest digest;
    private byte[] original;
    private java.util.function.BiConsumer<Integer, Boolean> progress;

    TransferBytes report(java.util.function.BiConsumer<Integer, Boolean> listener) {
        progress = listener;
        return this;
    }

    TransferBytes(long size, boolean computeDigest, BooleanSupplier cancelled) {
        this.size = size;
        this.cancelled = cancelled;
        try {
            digest = computeDigest ? MessageDigest.getInstance("SHA-256") : null;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    void copy(InputStream in, OutputStream out) throws IOException {
        if (in == null || out == null) throw new IOException();
        if (pipe == null) original = stream(in, out);
        else pipe.copy(in, out, percent -> {
            if (progress != null) progress.accept(percent, false);
        });
        if (progress != null) progress.accept(100, false);
    }

    void verify(InputStream in) throws IOException {
        if (in == null || original == null || !MessageDigest.isEqual(original, stream(in, null)))
            throw new IOException("目标内容不一致");
        if (progress != null) progress.accept(100, true);
    }

    private byte[] stream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        long total = 0;
        long next = 0;
        if (progress != null) progress.accept(0, out == null);
        while (true) {
            check();
            int n = in.read(buffer);
            if (n < 0) break;
            total += n;
            if (out != null) out.write(buffer, 0, n);
            if (digest != null) digest.update(buffer, 0, n);
            // 大文件按时间节流，完成时再报告 100%，避免每个数据块触发界面刷新。
            if (progress != null && size > 0 && total < size) {
                long now = System.nanoTime();
                if (now >= next) {
                    progress.accept((int) (100d * total / size), out == null);
                    next = now + 150_000_000L;
                }
            }
        }
        if (total != size || total == 0) throw new IOException("文件大小已变化");
        return digest == null ? null : digest.digest();
    }

    // 保存源摘要，供后续需要核对原件的操作使用。
    void remember(Media item) {
        if (original != null) item.transferredDigest = original;
    }

    static void verifySource(Media item, InputStream input) throws IOException {
        var check = new TransferBytes(item.size, true, () -> false);
        if (!MessageDigest.isEqual(item.transferredDigest, check.stream(input, null)))
            throw new RemoteActions.Changed();
    }

    void check() throws InterruptedIOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException();
    }
}
