package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.*;
import java.util.ArrayList;

/** 笔迹固定在预览图的像素坐标中，输出时与底图一起变换。 */
final class PhotoMarks {
    private record Stroke(Path path, float width, int color, boolean blur) {}
    private final ArrayList<Stroke> strokes = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix scale = new Matrix();
    private int width, height;
    private BitmapShader shader;
    Bitmap global;
    private Bitmap local;
    int globalLevel, localLevel;
    private RenderNode history;
    private int recorded;

    // 导出时只重算真正用到的模糊层，不修改预览持有的位图。
    void prepare(Bitmap source, java.util.function.BooleanSupplier stopped) {
        var worker = new GaussianBlur();
        if (global != null) global = exportedGlobal = worker.create(source, globalLevel, true, stopped);
        for (Stroke stroke : strokes) {
            if (!stroke.blur) continue;
            exportedLocal = global != null && globalLevel == localLevel ? global
                    : worker.create(source, localLevel, true, stopped);
            localBlur(exportedLocal);
            break;
        }
    }

    // 只有后台快照中重新生成的图层可主动释放，预览图仍可能被渲染线程使用。
    private Bitmap exportedGlobal, exportedLocal;

    void releaseExport() {
        if (exportedGlobal != null) exportedGlobal.recycle();
        if (exportedLocal != null && exportedLocal != exportedGlobal) exportedLocal.recycle();
        exportedLocal = exportedGlobal = null;
    }

    private void invalidateHistory() {
        if (history != null) history.discardDisplayList();
        recorded = 0;
    }

    // 局部强度统一调整，只保留当前模糊图，笔迹只记录范围。
    void localBlur(Bitmap bitmap) {
        invalidateHistory();
        local = bitmap;
        shader = null;
    }

    boolean changed() {
        return global != null || !strokes.isEmpty();
    }

    void clear() {
        invalidateHistory();
        global = null;
        shader = null;
        strokes.clear();
    }

    void copyFrom(PhotoMarks source) {
        width = source.width;
        height = source.height;
        globalLevel = source.globalLevel;
        localLevel = source.localLevel;
        global = source.global;
        localBlur(source.local);
        strokes.addAll(source.strokes);
    }

    void begin(Bitmap image, float x, float y, float size, int color, boolean blur) {
        width = image.getWidth();
        height = image.getHeight();
        Path path = new Path();
        path.moveTo(x, y);
        path.lineTo(x + .01f, y);
        strokes.add(new Stroke(path, Math.min(width, height) * size, color, blur));
    }

    void line(float x, float y) {
        strokes.get(strokes.size() - 1).path.lineTo(x, y);
    }

    void undo() {
        invalidateHistory();
        if (!strokes.isEmpty()) strokes.remove(strokes.size() - 1);
    }

    // 标记和模糊区域不能沿用原始高光细节，笔迹外的增益值保持不变。
    void maskGain(Canvas canvas, int w, int h, boolean mono) {
        if (strokes.isEmpty()) return;
        var mask = new Paint(Paint.ANTI_ALIAS_FLAG);
        mask.setColor(Color.BLACK);
        mask.setStyle(Paint.Style.STROKE);
        mask.setStrokeJoin(Paint.Join.ROUND);
        mask.setStrokeCap(Paint.Cap.ROUND);
        if (mono) mask.setBlendMode(BlendMode.CLEAR);
        canvas.save();
        canvas.scale((float) w / width, (float) h / height);
        for (var stroke : strokes) {
            mask.setStrokeWidth(stroke.width);
            canvas.drawPath(stroke.path, mask);
        }
        canvas.restore();
    }

    void draw(Canvas canvas, Bitmap source, Matrix matrix, Paint base) {
        if (global == null) canvas.drawBitmap(source, matrix, base);
        if (!changed()) return;
        canvas.save();
        canvas.concat(matrix);
        int w = source.getWidth(), h = source.getHeight();
        canvas.clipRect(0, 0, w, h);
        if (global != null) {
            scale.setScale((float) w / global.getWidth(), (float) h / global.getHeight());
            canvas.drawBitmap(global, scale, base);
        }
        if (!strokes.isEmpty()) {
            canvas.scale((float) w / width, (float) h / height);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            int last = strokes.size() - 1;
            // 仅在硬件预览中记录已完成的笔迹，当前路径仍实时绘制。
            if (canvas.isHardwareAccelerated() && last >= 4) {
                if (history == null) history = new RenderNode(tr(R.string.ui_previous_strokes));
                if (recorded != last || !history.hasDisplayList()) {
                    history.setPosition(0, 0, width, height);
                    Canvas recording = history.beginRecording();
                    try {
                        drawRange(recording, 0, last);
                    } finally {
                        history.endRecording();
                    }
                    recorded = last;
                }
                canvas.drawRenderNode(history);
                drawRange(canvas, last, last + 1);
            } else drawRange(canvas, 0, last + 1);
            paint.setShader(null);
        }
        canvas.restore();
    }

    private void drawRange(Canvas canvas, int start, int end) {
        for (int i = start; i < end; i++) {
            Stroke stroke = strokes.get(i);
            paint.setStrokeWidth(stroke.width);
            paint.setColor(stroke.color);
            if (stroke.blur) {
                // 局部笔刷共用同一张模糊图，移动时不重复创建着色器。
                if (shader == null) {
                    shader = new BitmapShader(local, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    scale.setScale((float) width / local.getWidth(), (float) height / local.getHeight());
                    shader.setLocalMatrix(scale);
                }
                paint.setShader(shader);
            } else paint.setShader(null);
            canvas.drawPath(stroke.path, paint);
        }
    }
}
