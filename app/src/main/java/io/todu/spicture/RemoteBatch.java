package io.todu.spicture;

import android.net.Uri;
import android.widget.TextView;
import android.widget.ProgressBar;

import androidx.core.content.FileProvider;

import java.util.ArrayList;
import java.util.List;

/** 串行获取选中的原件。仅授予分享目标只读权限。 */
final class RemoteBatch {
    private final Gallery g;
    private final List<Media> items;
    private final AppSheet dialog;
    private final TextView status, phase;
    private final ProgressBar progress;
    private final Media single;
    private final ArrayList<Uri> files = new ArrayList<>();
    private Runnable cancel;
    private int index;

    RemoteBatch(Gallery g) {
        this(g, null);
    }

    RemoteBatch(Gallery g, Media single) {
        this.g = g;
        this.single = single;
        items = single == null ? g.selection.snapshot() : List.of(single);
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
        var body = g.sheetBody(dialog, "准备分享");
        g.pad(status, 20, 12);
        body.addView(status, -1, -2);
        g.pad(progress, 20, 0);
        body.addView(progress, -1, g.dp(24));
        g.pad(phase, 20, 8);
        body.addView(phase, -1, -2);
        dialog.setOnDismissListener(d -> {
            if (cancel != null) cancel.run();
            g.net.previews.pause(false);
        });
        g.net.previews.pause(true);
        dialog.present(body, false);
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
        phase.setText("已完成 " + index + " / " + items.size() + "    下载 " + percent + "%");
    }

    private void next() {
        if (!active()) return;
        if (index == items.size()) {
            dialog.dismiss();
            g.batch.share(items, files);
            return;
        }
        var item = items.get(index);
        status.setText(item.name);
        var local = RemoteActions.localFile(g, item);
        if (local != null && local.isFile()) {
            phase.setText("已完成 " + index + " / " + items.size());
            ready(item);
        } else cancel = g.net.fetch(item, () -> ready(item), this::failed, false, this::report);
    }

    private void ready(Media item) {
        if (!active()) return;
        cancel = null;
        if (single != null) {
            progress.setProgress(progress.getMax());
            dialog.dismiss();
            RemoteActions.share(g, single);
            return;
        }
        g.io.execute(() -> {
            try {
                files.add(FileProvider.getUriForFile(g, g.getPackageName() + ".files",
                        RemoteActions.localFile(g, item), item.name));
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
        g.toast("无法获取所选文件");
    }
}
