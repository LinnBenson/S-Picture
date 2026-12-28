package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.net.Uri;
import android.widget.TextView;
import android.widget.ProgressBar;

import androidx.core.content.FileProvider;

import java.util.ArrayList;
import java.util.List;

/** 提前准备下一份原件，按选择顺序交付。仅授予分享目标只读权限。 */
final class RemoteBatch {
    private final Gallery g;
    private final List<Media> items;
    private final AppSheet dialog;
    private final TextView status, phase;
    private final ProgressBar progress;
    private final Media single;
    private final ArrayList<Uri> files = new ArrayList<>();
    private final List<java.io.File> held = new ArrayList<>();
    private Runnable cancel, cancelNext;
    private final boolean parallel;
    private int index;

    RemoteBatch(Gallery g) {
        this(g, null);
    }

    RemoteBatch(Gallery g, Media single) {
        this.g = g;
        this.single = single;
        items = single == null ? g.selection.snapshot() : List.of(single);
        parallel = items.size() > 1 && new NetworkConcurrency.Transfer(g.prefs).files(g.net.server, false) > 1;
        dialog = g.sheet();
        status = g.label("", 16, false);
        status.setSingleLine();
        status.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        phase = g.label("", 14, false);
        progress = new ProgressBar(g, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
    }

    void start() {
        if (items.isEmpty()) return;
        var body = g.sheetBody(dialog, tr(R.string.ui_prepare_to_share));
        g.pad(status, 20, 12);
        body.addView(status, -1, -2);
        g.pad(progress, 20, 0);
        body.addView(progress, -1, g.dp(24));
        g.pad(phase, 20, 8);
        body.addView(phase, -1, -2);
        dialog.setOnDismissListener(d -> {
            if (cancel != null) cancel.run();
            if (cancelNext != null) cancelNext.run();
            for (var file : held) DownloadCache.release(g, file);
            held.clear();
            g.net.previews.pause(this, false);
        });
        g.net.previews.pause(this, true);
        dialog.present(body, true);
        next();
    }

    private boolean active() {
        return dialog.isShowing() && !g.isDestroyed() && (single == null
                ? g.selection.active : g.viewer != null && g.viewer.m == single);
    }

    private void report(int percent) {
        if (!active()) return;
        // 每个文件占一份，进度条同时反映当前文件已下载的比例。
        progress.setProgress((int) ((index * 100L + percent) * 10 / items.size()));
        phase.setText(tr(R.string.ui_completed) + index + " / " + items.size() + tr(R.string.ui_download) + percent + "%");
    }

    private void next() {
        if (!active()) return;
        if (index == items.size()) {
            g.batch.share(items, files);
            dialog.dismiss();
            return;
        }
        var item = items.get(index);
        status.setText(item.name);
        // 先订阅当前文件，再解除预取订阅，避免切换时取消仍在下载的原件。
        boolean ahead = parallel && TransferBatch.width(items, index) > 1;
        Runnable previous = cancelNext;
        cancelNext = null;
        var local = DownloadCache.acquire(g, item);
        if (local != null) {
            phase.setText(tr(R.string.ui_completed) + index + " / " + items.size());
            ready(item, local);
        } else cancel = g.net.fetch(item, () -> {
            if (active()) ready(item, DownloadCache.acquire(g, item));
        }, this::failed, false, this::report, ahead ? 2 : 1);
        if (previous != null) previous.run();
        if (!ahead || !active()) return;
        var upcoming = items.get(index + 1);
        var cached = DownloadCache.acquire(g, upcoming);
        if (cached != null) held.add(cached);
        else cancelNext = g.net.fetch(upcoming, () -> {
            if (!active()) return;
            var file = DownloadCache.acquire(g, upcoming);
            if (file != null) held.add(file);
        }, () -> {}, false, null, 2);
    }

    private void ready(Media item, java.io.File file) {
        if (file == null) {
            failed();
            return;
        }
        held.add(file);
        cancel = null;
        if (single != null) {
            progress.setProgress(progress.getMax());
            RemoteActions.share(g, single);
            dialog.dismiss();
            return;
        }
        g.io.execute(() -> {
            try {
                files.add(FileProvider.getUriForFile(g, g.getPackageName() + ".files",
                        file, item.name));
                g.runOnUiThread(() -> {
                    if (!active()) return;
                    index++;
                    progress.setProgress((int) (index * 1000L / items.size()));
                    next();
                });
            } catch (RuntimeException e) {
                g.runOnUiThread(this::failed);
            }
        });
    }

    private void failed() {
        if (!active()) return;
        dialog.dismiss();
        g.toast(tr(R.string.ui_cannot_access_selected_files));
    }
}
