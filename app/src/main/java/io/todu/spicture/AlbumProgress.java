package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

/** 缩略图生成和单相册同步共用角标，扫描时转动，传输时按进度绘制。 */
final class AlbumProgress extends View {
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Gallery gallery;
    private String key;
    private int percent;
    private boolean syncing;

    AlbumProgress(Gallery g) {
        super(g);
        gallery = g;
        setBackground(g.shape(0xa0162432, 12));
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeWidth(g.dp(2));
    }

    void bind(String album) {
        key = album;
        syncing = key != null && !key.startsWith("net:");
        refresh();
    }

    void refreshProgress(String album) {
        if (album.equals(key) && percent != gallery.generating.progress(key)) refresh();
    }

    void refresh() {
        if (syncing) {
            var state = Backup.progress;
            percent = state == null ? -1 : state.percent();
        } else percent = key == null ? -2 : gallery.generating.progress(key);
        setVisibility(percent < -1 ? GONE : VISIBLE);
        if (percent < -1) return;
        int action = syncing ? R.string.ui_syncing : R.string.ui_generating_thumbnails;
        setContentDescription(percent < 0 ? tr(R.string.ui_waiting_or_scanning) : tr(action) + percent + "%");
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        gallery.generating.indicators.add(this);
        refresh();
    }

    @Override protected void onDetachedFromWindow() {
        gallery.generating.indicators.remove(this);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        // 传输进度由后台每半秒汇总一次，只有正在显示的单相册角标需要跟进。
        if (syncing) {
            var state = Backup.progress;
            if (percent != (state == null ? -1 : state.percent())) refresh();
        }
        float center = getWidth() / 2f;
        float radius = center * .65f;
        stroke.setColor(0x66ffffff);
        canvas.drawCircle(center, center, radius, stroke);
        stroke.setColor(Color.WHITE);
        float start = percent < 0 ? SystemClock.uptimeMillis() % 1200 * .3f : -90;
        canvas.drawArc(center - radius, center - radius, center + radius, center + radius,
                start, percent < 0 ? 100 : Math.max(3, percent * 3.6f), false, stroke);
        if (percent < 0) postInvalidateDelayed(40);
        else if (syncing) postInvalidateDelayed(500);
    }
}
