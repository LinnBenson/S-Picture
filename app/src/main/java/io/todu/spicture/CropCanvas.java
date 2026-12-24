package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.*;
import android.view.MotionEvent;
import android.view.View;

/** 预览仅变换绘制坐标，拖动时不重新解码或分配整张位图。 */
final class CropCanvas extends View {
    private final Gallery g;
    private final CropViewport viewport;
    private final int slop;
    private boolean adjusting, moved, wasEnlarged, pinching, multiTouch;
    final PhotoTransform edit = new PhotoTransform();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF frame = new RectF(), box = new RectF(), start = new RectF();
    private final Path corners = new Path();
    private Bitmap image;
    private Matrix matrix;
    private float ratio, downX, downY, dragScale;
    private int dx, dy;
    private boolean cropping = true;
    boolean drawing;
    int color = 0xffef3434;
    float brushSize = .02f;
    boolean blur;
    private boolean tracing, previewBrush;
    private final Path brushOutline = new Path();
    private final Runnable dismissBrush = this::hideBrush;
    private final Matrix inverse = new Matrix();
    private final float[] point = new float[2];
    Runnable changed;

    CropCanvas(Gallery g) {
        super(g);
        this.g = g;
        viewport = new CropViewport(this, g.dp(18));
        slop = android.view.ViewConfiguration.get(g).getScaledTouchSlop();
        setContentDescription(tr(R.string.ui_crop_area));
    }

    void setImage(Bitmap bitmap) {
        viewport.settle(false);
        image = bitmap;
        refresh();
    }

    float aspect() {
        if (image == null) return 1;
        float aspect = (float) image.getWidth() / image.getHeight();
        return edit.sideways() ? 1 / aspect : aspect;
    }

    void setCropping(boolean active) {
        if (cropping == active) return;
        adjusting = multiTouch = pinching = false;
        cropping = active;
        viewport.settle(edit.hasCrop());
    }

    @Override protected void onDetachedFromWindow() {
        viewport.settle(false);
        super.onDetachedFromWindow();
    }

    void rotate(int direction) {
        edit.rotate(direction);
        if (ratio > 0) ratio = 1 / ratio;
        refresh();
    }

    void constrain(float value) {
        ratio = value;
        if (value > 0) {
            float width = Math.min(1, value / aspect());
            float height = Math.min(1, aspect() / value);
            edit.crop.set((1-width)/2, (1-height)/2, (1+width)/2, (1+height)/2);
        }
        refresh();
        if (edit.hasCrop()) viewport.animate(true, box);
        else viewport.settle(false);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        adjusting = multiTouch = pinching = false;
        viewport.settle(edit.hasCrop());
        refresh();
    }

    void refresh() {
        if (image == null || getWidth() == 0 || getHeight() == 0) return;
        float margin = g.dp(18);
        float width = Math.min(getWidth() - 2 * margin, (getHeight() - 2 * margin) * aspect());
        if (width <= 0) return;
        float height = width / aspect();
        frame.set(0, 0, width, height);
        frame.offset((getWidth() - width) / 2, (getHeight() - height) / 2);
        matrix = edit.matrix(image.getWidth(), image.getHeight(), frame);
        updateBox();
    }

    private void updateBox() {
        RectF c = edit.crop;
        box.set(frame.left + c.left * frame.width(), frame.top + c.top * frame.height(),
                frame.left + c.right * frame.width(), frame.top + c.bottom * frame.height());
        invalidate();
        if (changed != null) changed.run();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (matrix == null || image == null) return;
        viewport.layout(frame, box, matrix);
        RectF selection = viewport.selection;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        canvas.save();
        canvas.clipRect(viewport.clip);
        edit.marks.draw(canvas, image, viewport.image, paint);
        if (!viewport.focused()) {
            canvas.clipOutRect(selection);
            canvas.drawColor(0x99091421);
        }
        canvas.restore();
        if (drawing) {
            if (previewBrush) drawBrush(canvas, selection);
            return;
        }
        if (!cropping || !viewport.focused()) drawGrid(canvas, selection);
        if (cropping) drawHandles(canvas, selection);
    }

    void showBrush(boolean tracking) {
        removeCallbacks(dismissBrush);
        previewBrush = true;
        invalidate();
        if (!tracking) postDelayed(dismissBrush, 450);
    }

    void hideBrush() {
        removeCallbacks(dismissBrush);
        if (!previewBrush) return;
        previewBrush = false;
        invalidate();
    }

    // 在原图坐标中按实际笔宽画轮廓，复用笔迹的缩放、旋转和透视变换。
    private void drawBrush(Canvas canvas, RectF selection) {
        if (!viewport.image.invert(inverse)) return;
        point[0] = selection.centerX();
        point[1] = selection.centerY();
        inverse.mapPoints(point);
        float radius = Math.min(image.getWidth(), image.getHeight()) * brushSize / 2;
        brushOutline.rewind();
        brushOutline.addCircle(point[0], point[1], radius, Path.Direction.CW);
        brushOutline.transform(viewport.image);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(g.dp(3));
        paint.setColor(0x99000000);
        canvas.drawPath(brushOutline, paint);
        paint.setStrokeWidth(g.dp(1));
        paint.setColor(Color.WHITE);
        canvas.drawPath(brushOutline, paint);
    }

    private void drawGrid(Canvas canvas, RectF box) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(g.dp(1));
        paint.setColor(0x88ffffff);
        for (int i = 1; i <= 2; i++) {
            float x = box.left + i * box.width() / 3;
            float y = box.top + i * box.height() / 3;
            canvas.drawLine(x, box.top, x, box.bottom, paint);
            canvas.drawLine(box.left, y, box.right, y, paint);
        }
        paint.setColor(Color.WHITE);
        canvas.drawRect(box, paint);
    }

    private void drawHandles(Canvas canvas, RectF box) {
        paint.setStyle(Paint.Style.STROKE);
        corners.rewind();
        float len = Math.min(g.dp(18), Math.min(box.width(), box.height()) / 3);
        for (int i = 0; i < 4; i++) {
            boolean left = i % 2 == 0, top = i < 2;
            float x = left ? box.left : box.right, y = top ? box.top : box.bottom;
            corners.moveTo(x + (left ? len : -len), y);
            corners.lineTo(x, y);
            corners.lineTo(x, y + (top ? len : -len));
        }
        paint.setStrokeWidth(g.dp(5));
        paint.setColor(0x77000000);
        canvas.drawPath(corners, paint);
        paint.setStrokeWidth(g.dp(3));
        paint.setColor(Color.WHITE);
        canvas.drawPath(corners, paint);
    }

    private int edge(float p, float a, float b) {
        float hit = Math.min(g.dp(24), (b - a) / 3);
        return Math.abs(p - a) <= hit ? -1 : Math.abs(p - b) <= hit ? 1 : 0;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (image == null || matrix == null || frame.isEmpty() || !isEnabled()) return false;
        if (drawing) return drawStroke(event);
        if (!cropping) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            multiTouch = pinching = adjusting = moved = false;
            start.set(box);
            wasEnlarged = viewport.enlarged();
        } else if (action == MotionEvent.ACTION_POINTER_DOWN || multiTouch) {
            return pinch(event);
        }
        float x = event.getX(), y = event.getY();
        switch (action) {
            case MotionEvent.ACTION_DOWN -> {
                viewport.layout(frame, box, matrix);
                RectF shown = viewport.selection;
                float hit = g.dp(24);
                // 第一指允许落在框外，仍可用第二指发起缩放。
                if (x < shown.left - hit || x > shown.right + hit
                        || y < shown.top - hit || y > shown.bottom + hit) return true;
                // 缩放途中也按画面里实际可见的手柄命中。
                dx = edge(x, shown.left, shown.right);
                dy = edge(y, shown.top, shown.bottom);
                downX = x;
                downY = y;
                adjusting = true;
                // 显示框外内容时保持当前倍率和位置。
                dragScale = viewport.lockForDrag();
            }
            case MotionEvent.ACTION_MOVE -> {
                if (!adjusting) return true;
                float offsetX = x - downX, offsetY = y - downY;
                if (!moved) {
                    float distance = dx == 0 && dy != 0 ? Math.abs(offsetY)
                            : dy == 0 && dx != 0 ? Math.abs(offsetX)
                            : Math.max(Math.abs(offsetX), Math.abs(offsetY));
                    if (distance < slop) return true;
                    // 扣掉触摸阈值，避免刚识别为拖动时选区突然扩大一截。
                    downX += offsetX * slop / distance;
                    downY += offsetY * slop / distance;
                    moved = true;
                }
                resize((x - downX) / dragScale, (y - downY) / dragScale);
                commitBox();
            }
            case MotionEvent.ACTION_UP -> {
                if (!adjusting) return true;
                adjusting = false;
                if (!moved) performClick();
                boolean focus = edit.hasCrop();
                viewport.animate(focus, box, moved && focus ? 220 : 0);
            }
            case MotionEvent.ACTION_CANCEL -> {
                if (!adjusting) return true;
                adjusting = false;
                if (moved) {
                    box.set(start);
                    commitBox();
                }
                viewport.animate(wasEnlarged, box);
            }
        }
        return true;
    }

    private boolean pinch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true;
                adjusting = false;
                pinching = event.getPointerCount() == 2;
                if (pinching) {
                    viewport.layout(frame, box, matrix);
                    viewport.beginPinch(event);
                }
            }
            case MotionEvent.ACTION_MOVE -> {
                if (pinching && event.getPointerCount() == 2) {
                    viewport.pinch(event, frame, box);
                    commitBox();
                }
            }
            case MotionEvent.ACTION_POINTER_UP -> {
                // 抬起一指后不把余下的手指当作拖角手势，防止松手时裁切框跳动。
                pinching = false;
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                multiTouch = pinching = false;
                boolean cancel = event.getActionMasked() == MotionEvent.ACTION_CANCEL;
                if (cancel) {
                    box.set(start);
                    commitBox();
                }
                viewport.animate(cancel ? wasEnlarged : edit.hasCrop(), box, cancel ? 0 : 220);
            }
        }
        return true;
    }

    private void commitBox() {
        box.intersect(frame);
        edit.crop.set((box.left-frame.left)/frame.width(), (box.top-frame.top)/frame.height(),
                (box.right-frame.left)/frame.width(), (box.bottom-frame.top)/frame.height());
        updateBox();
    }

    // 反向映射触点，折叠屏尺寸变化和透视校正都不改变已有笔迹的位置。
    private boolean drawStroke(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            hideBrush();
            viewport.layout(frame, box, matrix);
            if (!viewport.selection.contains(event.getX(), event.getY())
                    || !viewport.image.invert(inverse)) return false;
            tracing = true;
        } else if (!tracing) return false;
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            edit.marks.undo();
            tracing = false;
        } else {
            RectF box = viewport.selection;
            for (int i = 0; i <= event.getHistorySize(); i++) {
                boolean last = i == event.getHistorySize();
                point[0] = clamp(last ? event.getX() : event.getHistoricalX(i), box.left, box.right);
                point[1] = clamp(last ? event.getY() : event.getHistoricalY(i), box.top, box.bottom);
                inverse.mapPoints(point);
                if (action == MotionEvent.ACTION_DOWN)
                    edit.marks.begin(image, point[0], point[1], brushSize, color, blur);
                else edit.marks.line(point[0], point[1]);
            }
            if (action == MotionEvent.ACTION_UP) {
                tracing = false;
                performClick();
            }
        }
        invalidate();
        if (!tracing) changed.run();
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }

    private float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
    }

    // 拖角固定对角，拖边固定对边中点。固定比例时同时约束两个方向的最大尺寸。
    private void resize(float x, float y) {
        if (dx == 0 && dy == 0) {
            box.set(start);
            box.offset(clamp(x, frame.left-start.left, frame.right-start.right),
                    clamp(y, frame.top-start.top, frame.bottom-start.bottom));
            return;
        }
        float ax = dx < 0 ? start.right : dx > 0 ? start.left : start.centerX();
        float ay = dy < 0 ? start.bottom : dy > 0 ? start.top : start.centerY();
        float maxW = dx < 0 ? ax-frame.left : dx > 0 ? frame.right-ax
                : 2 * Math.min(ax-frame.left, frame.right-ax);
        float maxH = dy < 0 ? ay-frame.top : dy > 0 ? frame.bottom-ay
                : 2 * Math.min(ay-frame.top, frame.bottom-ay);
        float min = g.dp(42);
        float w = start.width() + dx*x, h = start.height() + dy*y;
        if (ratio > 0) {
            float max = Math.min(maxW, maxH*ratio);
            // 拖角时把手指位移投影到固定比例的对角线，避免横纵主轴反复切换。
            float target = dx == 0 ? h * ratio : w;
            if (dx != 0 && dy != 0)
                target = start.width() + (dx * x * ratio + dy * y) * ratio / (ratio * ratio + 1);
            float minimum = Math.min(start.width(), min * Math.max(1, ratio));
            w = clamp(target, Math.min(max, minimum), max);
            h = w / ratio;
        } else {
            w = clamp(w, Math.min(start.width(), Math.min(min, maxW)), maxW);
            h = clamp(h, Math.min(start.height(), Math.min(min, maxH)), maxH);
        }
        float l = ax + (dx-1)*w/2, t = ay + (dy-1)*h/2;
        box.set(l, t, l+w, t+h);
    }
}
