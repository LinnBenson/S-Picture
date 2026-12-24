package io.todu.spicture;

import android.graphics.Canvas;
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

        GlassBar(boolean upper) {
            super(viewer.g);
            this.upper = upper;
            setOrientation(upper ? HORIZONTAL : VERTICAL);
            setGravity(upper ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
            setWillNotDraw(false);
            scale = FrostedShell.sampleScale(viewer.g);
            strip = FrostedShell.blurNode(upper ? "查看页顶栏" : "照片操作栏");
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            // 系统播放器的独立表面不在视图绘制指令内，保留半透明底色。
            if (Build.VERSION.SDK_INT < 31 || !canvas.isHardwareAccelerated()
                    || viewer.video instanceof SurfaceView) {
                canvas.drawColor(AppTheme.color(0xb8f8fbff, 0xd010151c));
                return;
            }
            int width = getWidth(), height = getHeight();
            if (width == 0 || height == 0) return;
            strip.setPosition(0, 0, (width + scale - 1) / scale, (height + scale - 1) / scale);
            var layer = strip.beginRecording();
            layer.drawColor(viewer.m.video() ? android.graphics.Color.BLACK : Screen.BG);
            layer.scale(1f / scale, 1f / scale);
            layer.translate(-getLeft(), -getTop());
            layer.drawRenderNode(media);
            strip.endRecording();
            int save = canvas.save();
            canvas.scale(scale, scale);
            canvas.drawRenderNode(strip);
            canvas.restoreToCount(save);
            // 视频黑边上略加白色，保证深色标题和系统图标仍能辨认。
            canvas.drawColor(viewer.m.video() ? AppTheme.color(0x9cf8fbff, 0xc510151c) : FrostedShell.tint(upper));
        }
    }
}
