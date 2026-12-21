package io.todu.spicture;

import android.graphics.*;
import android.os.Build;

import java.io.IOException;
import java.io.InputStream;

/** 编辑使用 SDR 底图和原始增益参数，增益图按自己的分辨率同步变换。 */
final class EditedHdr {
    static boolean gain(Bitmap bitmap) {
        return Build.VERSION.SDK_INT >= 34 && bitmap != null && bitmap.hasGainmap();
    }

    static void apply(Bitmap source, Bitmap output, PhotoTransform edit, Matrix transform) {
        if (!gain(source) || edit.marks.global != null || output.hasAlpha()) return;
        var gain = source.getGainmap();
        Bitmap data = gain.getGainmapContents();
        float sx = (float) data.getWidth() / source.getWidth();
        float sy = (float) data.getHeight() / source.getHeight();
        int w = Math.max(1, Math.round(output.getWidth() * (edit.sideways() ? sy : sx)));
        int h = Math.max(1, Math.round(output.getHeight() * (edit.sideways() ? sx : sy)));
        boolean mono = data.getConfig() == Bitmap.Config.ALPHA_8;
        Bitmap layer = Bitmap.createBitmap(w, h, mono ? Bitmap.Config.ALPHA_8 : Bitmap.Config.ARGB_8888);
        Matrix matrix = new Matrix(transform);
        matrix.postScale((float) w / output.getWidth(), (float) h / output.getHeight());
        Canvas canvas = new Canvas(layer);
        canvas.concat(matrix);
        canvas.drawBitmap(data, null, new Rect(0, 0, source.getWidth(), source.getHeight()),
                new Paint(Paint.FILTER_BITMAP_FLAG));
        edit.marks.maskGain(canvas, source.getWidth(), source.getHeight(), mono);
        if (Build.VERSION.SDK_INT >= 35) output.setGainmap(new Gainmap(gain, layer));
        else {
            // Android 14 没有复制构造器，原图只供当前导出任务使用。
            gain.setGainmapContents(layer);
            output.setGainmap(gain);
        }
    }

    // 写入 EXIF 和实况目录后再读回，避免把缺少增益图的成品覆盖到原片上。
    static void verify(InputStream stream) throws IOException {
        if (stream == null) throw new IOException();
        var options = new BitmapFactory.Options();
        options.inSampleSize = 4;
        Bitmap decoded = BitmapFactory.decodeStream(stream, null, options);
        try {
            if (!gain(decoded)) throw new IOException("未保留 HDR 增益图");
        } finally {
            if (decoded != null) decoded.recycle();
        }
    }
}
