package io.todu.spicture;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.ParcelFileDescriptor;

import com.awxkee.jxlcoder.*;
import com.bumptech.glide.load.Option;
import com.bumptech.glide.load.Options;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** 详情和网格共用解码入口。只按目标尺寸生成位图，不为缩略图展开所有图层或帧。 */
final class PhotoFormats {
    static final Option<String> MIME = Option.memory("io.todu.spicture.photoFormat", "");
    enum Kind { PSD, CR3, JXL, TIFF }

    static Kind identify(byte[] data, Options options) {
        if (data.length < 12) return null;
        var b = ByteBuffer.wrap(data);
        if (b.getInt(0) == 0x38425053) return Kind.PSD;
        if (b.getShort(0) == (short) 0xff0a || (b.getInt(0) == 12 && b.getInt(4) == 0x4a584c20
                && b.getInt(8) == 0x0d0a870a)) return Kind.JXL;
        if (b.getInt(4) == 0x66747970 && b.getInt(8) == 0x63727820) return Kind.CR3;
        // 很多 RAW 也以 TIFF 标记开头，不要抢走系统的相机解码路径。
        if ((b.getInt(0) == 0x49492a00 || b.getInt(0) == 0x4d4d002a)
                && "image/tiff".equals(options.get(MIME))) return Kind.TIFF;
        return null;
    }

    static synchronized Bitmap read(ParcelFileDescriptor file, Kind kind, int edge) throws IOException {
        int side = edge > 0 ? Math.min(edge, 4096) : 4096;
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(file.dup())) {
            var channel = input.getChannel();
            return switch (kind) {
                case PSD -> PsdComposite.read(channel, side);
                case CR3 -> canon(channel, side);
                case TIFF -> Tiff.decode(file.getFd(), side);
                case JXL -> jxl(channel, side);
            };
        } catch (LinkageError | RuntimeException | OutOfMemoryError error) {
            throw new IOException("图片解码失败", error);
        }
    }

    private static final class Tiff {
        static { System.loadLibrary("picture_tiff"); }
        @androidx.annotation.Keep
        static Bitmap create(int width, int height) {
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        }

        static native Bitmap decode(int descriptor, int side);
    }

    private static Bitmap jxl(FileChannel file, int side) throws IOException {
        long length = file.size();
        if (length <= 0 || length > 96L << 20) return null;
        // 网络代理文件可能中途取消，显式读取可处理短读，避免映射失效页。
        var buffer = ByteBuffer.allocateDirect((int) length);
        while (buffer.hasRemaining()) {
            if (file.read(buffer, buffer.position()) <= 0) throw new IOException();
        }
        buffer.flip();
        return JxlCoder.INSTANCE.decodeSampled(buffer, side, side, PreferredColorConfig.RGBA_8888,
                ScaleMode.FIT, JxlResizeFilter.BILINEAR);
    }

    // 跳过不相关的 ISO 容器块，仅访问佳能预览块或媒体数据起始处的 JPEG。
    private static Bitmap canon(FileChannel file, int side) throws IOException {
        long size = file.size();
        long offset = 0, thumbnail = -1;
        var header = ByteBuffer.allocate(32);
        for (int boxes = 0; offset + 8 <= size && boxes < 256; boxes++) {
            header.clear();
            if (file.read(header, offset) < 8) break;
            long length = Integer.toUnsignedLong(header.getInt(0));
            int type = header.getInt(4);
            int prefix = length == 1 ? 16 : 8;
            if (length == 1 && header.position() >= 16) length = header.getLong(8);
            if (length == 0) length = size - offset;
            if (length < prefix || length > size - offset) break;
            if (type == 0x75756964 || type == 0x6d646174 || type == 0x50525657 || type == 0x6d6f6f76) {
                int probe = (int) Math.min(length - prefix, type == 0x6d6f6f76 ? 256 << 10 : 4096);
                byte[] data = new byte[probe];
                int count = file.read(ByteBuffer.wrap(data), offset + prefix);
                for (int i = 0; i + 3 <= count; i++) {
                    if (data[i] != -1 || data[i + 1] != -40 || data[i + 2] != -1) continue;
                    long start = offset + prefix + i;
                    var options = new BitmapFactory.Options();
                    options.inJustDecodeBounds = true;
                    file.position(start);
                    BitmapFactory.decodeStream(java.nio.channels.Channels.newInputStream(file), null, options);
                    int longest = Math.max(options.outWidth, options.outHeight);
                    if (longest <= 0 || longest > 32768) break;
                    if (type == 0x6d6f6f76 && longest < side) {
                        thumbnail = start;
                        break;
                    }
                    options.inSampleSize = Math.max(1, Integer.highestOneBit(longest / side));
                    options.inJustDecodeBounds = false;
                    file.position(start);
                    Bitmap result = BitmapFactory.decodeStream(java.nio.channels.Channels.newInputStream(file), null, options);
                    if (result != null) return result;
                    break;
                }
            }
            offset += length;
        }
        if (thumbnail < 0) return null;
        file.position(thumbnail);
        return BitmapFactory.decodeStream(java.nio.channels.Channels.newInputStream(file));
    }
}
