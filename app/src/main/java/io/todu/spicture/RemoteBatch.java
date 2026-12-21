package io.todu.spicture;

import android.net.Uri;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import java.util.ArrayList;
import java.util.List;

/** 串行获取选中的原件。仅授予分享目标只读权限。 */
final class RemoteBatch {
    private final Gallery g;
    private final List<Media> items;
    private final AppSheet dialog;
    private final TextView status;
    private final ArrayList<Uri> files = new ArrayList<>();
    private Runnable cancel;
    private int index;

    RemoteBatch(Gallery g) {
        this.g = g;
        items = g.selection.snapshot();
        dialog = g.sheet();
        status = g.label("", 16, false);
    }

    void start() {
        if (items.isEmpty()) return;
        var body = g.sheetBody(dialog, "准备分享");
        g.pad(status, 20, 12);
        body.addView(status, -1, -2);
        dialog.setOnDismissListener(d -> {
            if (cancel != null) cancel.run();
            g.net.previews.pause(false);
        });
        g.net.previews.pause(true);
        dialog.present(body, false);
        next();
    }

    private boolean active() {
        return dialog.isShowing() && !g.isDestroyed() && g.selection.active;
    }

    private void next() {
        if (!active()) return;
        if (index == items.size()) {
            dialog.dismiss();
            g.batch.share(items, files);
            return;
        }
        var item = items.get(index);
        status.setText((index + 1) + " / " + items.size() + "   " + item.name);
        var local = RemoteActions.localFile(g, item);
        if (local != null && local.isFile()) ready(item);
        else cancel = g.net.fetch(item, () -> ready(item), this::failed);
    }

    private void ready(Media item) {
        if (!active()) return;
        cancel = null;
        g.io.execute(() -> {
            try {
                files.add(FileProvider.getUriForFile(g, g.getPackageName() + ".files",
                        RemoteActions.localFile(g, item), item.name));
                g.runOnUiThread(() -> {
                    index++;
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
