package io.todu.spicture;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RenderNode;
import android.os.Build;
import android.view.Gravity;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/** 查看页共用媒体的绘制指令，只有栏内窄条需要额外的模糊图层。 */
final class FrostedStage extends FrameLayout {
    private final Viewer viewer;
    private final RenderNode media = new RenderNode("查看页媒体");

    FrostedStage(Viewer viewer) {
        super(viewer.g);
        this.viewer = viewer;
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (Build.VERSION.SDK_INT < 31 || !canvas.isHardwareAccelerated()) {
            super.dispatchDraw(canvas);
            return;
        }
        // 只记录一次子视图。正常画面和栏背景都引用同一节点，视频无需逐帧读回位图。
        media.setPosition(0, 0, getWidth(), getHeight());
        var recording = media.beginRecording();
        try {
            super.dispatchDraw(recording);
        } finally {
            media.endRecording();
        }
        canvas.drawRenderNode(media);
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        media.discardDisplayList();
    }

    LinearLayout bar(boolean upper) {
        return new GlassBar(upper);
    }

    private final class GlassBar extends LinearLayout {
        private final boolean upper;
        private final RenderNode strip;
        private final int scale;
        private final Path panel;
        private final Paint edge;

        GlassBar(boolean upper) {
            super(viewer.g);
            this.upper = upper;
            setOrientation(upper ? HORIZONTAL : VERTICAL);
            setGravity(upper ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
            setWillNotDraw(false);
            scale = FrostedShell.sampleScale(viewer.g);
            strip = FrostedShell.blurNode(upper ? "查看页顶栏" : "查看页操作栏");
            if (!upper && viewer.m.video()) {
                panel = new Path();
                edge = new Paint(Paint.ANTI_ALIAS_FLAG);
                edge.setStyle(Paint.Style.STROKE);
                edge.setColor(AppTheme.color(0x480f2740, 0x50ffffff));
                edge.setStrokeWidth(Math.max(1, viewer.g.dp(.5f)));
            } else {
                panel = null;
                edge = null;
            }
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            if (panel == null) return;
            panel.rewind();
            if (getChildCount() > 0) {
                int radius = viewer.g.dp(24);
                panel.addRoundRect(getPaddingLeft(), getPaddingTop(), getWidth() - getPaddingRight(),
                        getHeight() - getPaddingBottom(), radius, radius, Path.Direction.CW);
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (panel == null) {
                drawStrip(canvas, 0, 0, getWidth(), getHeight());
                return;
            }
            if (panel.isEmpty()) return;
            // 时间轴和按钮共用一层磨砂，采样范围限定在面板内。
            int save = canvas.save();
            canvas.clipPath(panel);
            drawStrip(canvas, getPaddingLeft(), getPaddingTop(),
                    getWidth() - getPaddingLeft() - getPaddingRight(),
                    getHeight() - getPaddingTop() - getPaddingBottom());
            canvas.restoreToCount(save);
            canvas.drawPath(panel, edge);
        }

        private void drawStrip(Canvas canvas, int x, int y, int width, int height) {
            if (width <= 0 || height <= 0) return;
            // 系统播放器的独立表面不在视图绘制指令内，保留半透明底色。
            if (Build.VERSION.SDK_INT < 31 || !canvas.isHardwareAccelerated()
                    || viewer.video instanceof SurfaceView) {
                canvas.drawColor(panel == null ? AppTheme.color(0xb8f8fbff, 0xd010151c)
                        : (Screen.SURFACE & 0xffffff) | 0xcc000000);
                return;
            }
            strip.setPosition(0, 0, (width + scale - 1) / scale, (height + scale - 1) / scale);
            var layer = strip.beginRecording();
            layer.drawColor(viewer.m.video() ? android.graphics.Color.BLACK : Screen.BG);
            layer.scale(1f / scale, 1f / scale);
            layer.translate(-getLeft() - x, -getTop() - y);
            layer.drawRenderNode(media);
            strip.endRecording();
            int save = canvas.save();
            canvas.translate(x, y);
            canvas.scale(scale, scale);
            canvas.drawRenderNode(strip);
            canvas.restoreToCount(save);
            // 视频黑边上略加白色，保证深色标题和系统图标仍能辨认。
            if (panel != null) canvas.drawColor((Screen.SURFACE & 0xffffff) | 0xad000000);
            else canvas.drawColor(viewer.m.video() ? AppTheme.color(0x9cf8fbff, 0xc510151c) : FrostedShell.tint(upper));
        }
    }
}
