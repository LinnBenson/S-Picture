package io.todu.spicture;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.os.ParcelFileDescriptor;
import android.system.Os;

import androidx.exifinterface.media.ExifInterface;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;
import com.caverock.androidsvg.SVG;
import com.caverock.androidsvg.SVGParseException;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** 系统位图解码器无法处理时，再尝试矢量图或相机文件内嵌的预览。 */
final class ExtraImages implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {
    private static final int SVG_LIMIT = 4 << 20;
    private static final int HEADER = 1024;
    private final Glide glide;

    ExtraImages(Glide glide) {
        this.glide = glide;
        SVG.setInternalEntitiesEnabled(false);
    }

    private static boolean svg(byte[] data) {
        int index = 0;
        if (data.length >= 3 && data[0] == (byte) 0xef && data[1] == (byte) 0xbb
                && data[2] == (byte) 0xbf) index = 3;
        while (index < data.length && Character.isWhitespace(data[index])) index++;
        if (index >= data.length || data[index] != '<') return false;
        return new String(data, 0, Math.min(data.length, HEADER), StandardCharsets.UTF_8)
                .toLowerCase(Locale.ROOT).contains("<svg");
    }

    static boolean camera(byte[] data) {
        if (data.length < 4) return false;
        return (data[0] == 'I' && data[1] == 'I') || (data[0] == 'M' && data[1] == 'M')
                || (data[0] == 'F' && data[1] == 'U' && data[2] == 'J' && data[3] == 'I');
    }

    private static byte[] header(ParcelFileDescriptor file) throws IOException {
        byte[] bytes = new byte[HEADER];
        try {
            Os.pread(file.getFileDescriptor(), bytes, 0, HEADER, 0);
            return bytes;
        } catch (android.system.ErrnoException error) {
            throw new IOException(error);
        }
    }

    @Override
    public boolean handles(ParcelFileDescriptor file, Options options) throws IOException {
        byte[] bytes = header(file);
        return camera(bytes) || (file.getStatSize() <= SVG_LIMIT && svg(bytes));
    }

    @Override
    public BitmapResource decode(ParcelFileDescriptor file, int w, int h, Options options)
            throws IOException {
        Bitmap result;
        if (camera(header(file))) {
            result = embedded(new ExifInterface(file.getFileDescriptor()), Math.max(w, h));
        } else {
            long size = file.getStatSize();
            if (size <= 0 || size > SVG_LIMIT) return null;
            try (var stream = new ParcelFileDescriptor.AutoCloseInputStream(file.dup())) {
                stream.getChannel().position(0);
                result = vector(stream, (int) size, Math.max(w, h));
            }
        }
        return BitmapResource.obtain(result, glide.getBitmapPool());
    }

    static Bitmap preview(RemoteSource source, byte[] header, int edge) throws IOException {
        // 缩略图只读有限的文件头，不为查找预览下载整个 RAW 文件。
        if (camera(header)) {
            int count = (int) Math.min(source.getSize(), 1 << 20);
            byte[] data = header;
            if (count > header.length) {
                data = new byte[count];
                new DataInputStream(source.input()).readFully(data);
            }
            return RemotePreview.embedded(new ExifInterface(new ByteArrayInputStream(data)), edge);
        }
        if (source.getSize() <= SVG_LIMIT && svg(header))
            return vector(source.input(), (int) source.getSize(), edge);
        return null;
    }

    private static Bitmap embedded(ExifInterface exif, int edge) {
        byte[] data = exif.getThumbnail();
        if (data == null) return null;
        var options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        int size = Math.max(options.outWidth, options.outHeight);
        int limit = edge > 0 ? Math.min(edge, 4096) : 4096;
        options.inSampleSize = Math.max(1, Integer.highestOneBit(size / limit));
        options.inJustDecodeBounds = false;
        return RemotePreview.orient(BitmapFactory.decodeByteArray(data, 0, data.length, options),
                exif.getRotationDegrees(), exif.isFlipped());
    }

    private static Bitmap vector(java.io.InputStream stream, int size, int edge) throws IOException {
        byte[] data = new byte[size];
        new DataInputStream(stream).readFully(data);
        try {
            SVG svg = SVG.getFromInputStream(new ByteArrayInputStream(data));
            float ratio = svg.getDocumentAspectRatio();
            if (!Float.isFinite(ratio) || ratio <= 0) ratio = 1;
            if (svg.getDocumentViewBox() == null && svg.getDocumentWidth() > 0
                    && svg.getDocumentHeight() > 0)
                svg.setDocumentViewBox(0, 0, svg.getDocumentWidth(), svg.getDocumentHeight());
            int side = edge > 0 ? Math.min(3072, edge) : 2048;
            int w = ratio >= 1 ? side : Math.max(1, Math.round(side * ratio));
            int h = ratio <= 1 ? side : Math.max(1, Math.round(side / ratio));
            Bitmap output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            svg.setDocumentWidth("100%");
            svg.setDocumentHeight("100%");
            svg.renderToCanvas(new Canvas(output));
            return output;
        } catch (SVGParseException error) {
            throw new IOException("无法读取 SVG", error);
        }
    }
}
