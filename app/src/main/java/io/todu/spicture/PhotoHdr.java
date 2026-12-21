package io.todu.spicture;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.widget.ImageView;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.Window;

/** 只为当前大图切换窗口色彩模式，列表和后台预览不参与切换。 */
final class PhotoHdr {
    private int previous = -1;
    private float previousRatio;
    private ValueAnimator transition;
    private ImageView overlay;
    private float peak, progress, departure;

    private static boolean supported(Gallery g) {
        return Build.VERSION.SDK_INT >= 34 && g.getDisplay() != null && g.getDisplay().isHdr();
    }

    // 预览缓存可能已经过 SDR 转换，首次查看需要由系统解码原文件。
    static boolean needsOriginal(Gallery g, Media item) {
        return !item.checkedSdr && !item.video() && supported(g)
                && ImageDecoder.isMimeTypeSupported(item.mime);
    }

    static boolean hasHdr(Drawable drawable) {
        if (Build.VERSION.SDK_INT < 34 || !(drawable instanceof BitmapDrawable image)) return false;
        var bitmap = image.getBitmap();
        if (bitmap.isRecycled()) return false;
        if (bitmap.hasGainmap()) return true;
        ColorSpace space = bitmap.getColorSpace();
        return ColorSpace.get(ColorSpace.Named.BT2020_PQ).equals(space)
                || ColorSpace.get(ColorSpace.Named.BT2020_HLG).equals(space);
    }

    // Android 14 没有窗口亮度范围接口，在解码线程准备一层短暂的 SDR 画面。
    static Bitmap baseLayer(Drawable drawable) {
        if (Build.VERSION.SDK_INT != 34 || !hasHdr(drawable)) return null;
        Bitmap source = ((BitmapDrawable) drawable).getBitmap();
        int w = source.getWidth(), h = source.getHeight();
        double scale = Math.min(1, Math.sqrt(1500000d / ((double) w * h)));
        try {
            Bitmap base = Bitmap.createBitmap(Math.max(1, (int) (w * scale)),
                    Math.max(1, (int) (h * scale)), Bitmap.Config.ARGB_8888);
            new Canvas(base).drawBitmap(source, null, new Rect(0, 0, base.getWidth(), base.getHeight()),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            return base;
        } catch (RuntimeException | OutOfMemoryError unavailable) {
            return null;
        }
    }

    void show(Viewer viewer, Drawable drawable, Bitmap base) {
        Gallery g = viewer.g;
        if (!supported(g) || !hasHdr(drawable)) {
            reset(g);
            return;
        }
        // 无法分配过渡图时保留 SDR，避免低内存设备直接跳到峰值亮度。
        if (previous >= 0 || Build.VERSION.SDK_INT == 34 && base == null) return;
        Window window = g.getWindow();
        previous = window.getColorMode();
        if (Build.VERSION.SDK_INT >= 35) {
            previousRatio = window.getDesiredHdrHeadroom();
            window.setDesiredHdrHeadroom(1f);
        } else if (base != null) {
            overlay = new ImageView(g);
            overlay.setScaleType(ImageView.ScaleType.FIT_CENTER);
            overlay.setImageBitmap(base);
            viewer.mediaLayer.addView(overlay, -1, -1);
        }
        window.setColorMode(ActivityInfo.COLOR_MODE_HDR);
        // 先显示普通亮度，再平滑增加高光余量。限制峰值，避免暗环境下过亮。
        peak = 4f;
        if (Build.VERSION.SDK_INT >= 35) {
            var gain = ((BitmapDrawable) drawable).getBitmap().getGainmap();
            if (gain != null) peak = Math.max(1f, Math.min(peak, gain.getDisplayRatioForFullHdr()));
        }
        progress = 0;
        rise(window);
    }

    boolean active() {
        return previous >= 0;
    }

    private void rise(Window window) {
        if (departure > 0 || progress >= 1 || transition != null) return;
        transition = ValueAnimator.ofFloat(progress, 1f);
        transition.setDuration(Math.max(1, Math.round(650 * (1 - progress))));
        if (progress == 0) transition.setStartDelay(80);
        transition.addUpdateListener(animation -> {
            progress = (float) animation.getAnimatedValue();
            apply(window);
        });
        transition.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                transition = null;
            }
        });
        transition.start();
    }

    // 离开时冻结尚未完成的提亮动画。手势取消后，从原有亮度继续提亮。
    void departure(Gallery g, float fraction) {
        float next = Math.min(1f, Math.max(0f, fraction));
        if (next == departure) return;
        departure = next;
        if (!active()) return;
        if (transition != null) transition.cancel();
        apply(g.getWindow());
        if (departure == 0) rise(g.getWindow());
    }

    private void apply(Window window) {
        float strength = progress * (1f - departure);
        if (Build.VERSION.SDK_INT >= 35) {
            window.setDesiredHdrHeadroom(1f + (peak - 1f) * strength);
        } else if (overlay != null) {
            // Android 14 回程复用同一张 SDR 底图，避免在滑动中重新分配位图。
            overlay.setAlpha(1f - strength);
        }
    }

    void reset(Gallery g) {
        departure = 0;
        if (!active()) return;
        if (transition != null) transition.cancel();
        if (overlay != null) {
            if (overlay.getParent() instanceof android.view.ViewGroup parent) parent.removeView(overlay);
            overlay.setImageDrawable(null);
            overlay = null;
        }
        Window window = g.getWindow();
        if (window.getColorMode() == ActivityInfo.COLOR_MODE_HDR) window.setColorMode(previous);
        if (Build.VERSION.SDK_INT >= 35) window.setDesiredHdrHeadroom(previousRatio);
        previous = -1;
    }
}
