package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.provider.MediaStore;

import java.util.*;

/** 批量写操作按提交时的选择快照执行，拒绝或启动失败时保留原选择。 */
final class BatchActions {
    static final int REQUEST = 54;
    private final Gallery g;
    private boolean verifying;
    private List<Media> trashing = List.of();
    private List<Uri> restoring;

    BatchActions(Gallery g) {
        this.g = g;
    }

    private ArrayList<Uri> uris(List<Media> items) {
        ArrayList<Uri> result = new ArrayList<>(items.size());
        for (Media m : items) result.add(m.uri);
        return result;
    }

    void share() {
        List<Media> items = g.selection.snapshot();
        if (items.isEmpty()) return;
        share(items, uris(items));
    }

    void share(List<Media> items, ArrayList<Uri> files) {
        String type = items.get(0).video() ? "video/*" : "image/*";
        for (Media item : items)
            if (item.video() != items.get(0).video()) {
                type = "*/*";
                break;
            }
        Intent intent =
                new Intent(Intent.ACTION_SEND_MULTIPLE)
                        .setType(type)
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, files)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ClipData data = ClipData.newRawUri("S Picture", files.get(0));
        for (int i = 1; i < files.size(); i++) data.addItem(new ClipData.Item(files.get(i)));
        intent.setClipData(data);
        try {
            g.startActivity(Intent.createChooser(intent, tr(R.string.ui_share)));
            if (items.get(0).remote != null) DownloadCache.shared(g, items);
        } catch (ActivityNotFoundException e) {
            g.toast(tr(R.string.ui_no_app_available_for_sharing));
        } catch (RuntimeException e) {
            g.toast(tr(R.string.ui_cannot_share_check_permissions_or_share));
        }
    }

    void restore() {
        if (!"已删除".equals(g.album)) return;
        submit(true);
    }

    void trash() {
        if ("已删除".equals(g.album)) return;
        submit(false);
    }

    private void submit(boolean restore) {
        if (busy() || g.selection.size() == 0) return;
        var selected = g.selection.snapshot();
        if (selected.size() > 2000) {
            g.toast(tr(R.string.ui_select_up_to_2_000_items));
            return;
        }
        if (restore) send(selected, true);
        else MediaManagement.confirmTrash(g, selected, () -> send(selected, false));
    }

    private void send(List<Media> selected, boolean restore) {
        if (busy()) return;
        var files = uris(selected);
        try {
            var request = MediaStore.createTrashRequest(g.getContentResolver(), files, !restore);
            if (restore) restoring = files;
            g.startIntentSenderForResult(request.getIntentSender(), REQUEST, null, 0, 0, 0);
            if (!restore) trashing = selected;
        } catch (SecurityException e) {
            restoring = null;
            g.toast(tr(R.string.ui_cannot_access_selection_check_album_permissions));
        } catch (IntentSender.SendIntentException | RuntimeException e) {
            restoring = null;
            g.toast(tr(R.string.ui_submission_failed_try_smaller_batches));
        }
    }

    void result(int code) {
        var trashed = trashing;
        trashing = List.of();
        if (trashed.isEmpty() && restoring == null) return;
        if (code != Activity.RESULT_OK) {
            restoring = null;
            g.toast(tr(R.string.ui_not_confirmed_selection_kept));
            return;
        }
        if (restoring != null) {
            g.reload();
            return;
        }
        verifyTrash(trashed, true);
    }

    private boolean busy() {
        return verifying || !trashing.isEmpty() || restoring != null;
    }

    void verifyTrash(List<Media> items, boolean batch) {
        verifying = true;
        g.io.execute(() -> {
            var result = LocalTrash.verify(g.getContentResolver(), items);
            g.runOnUiThread(() -> {
                verifying = false;
                if (g.isDestroyed()) return;
                g.discardLocal(result.moved());
                if (batch && items.equals(g.selection.snapshot())) g.selection.clear();
                if (batch || result.moved().isEmpty()) g.toast(result.message());
                g.reload();
            });
        });
    }

    boolean restoring() {
        return restoring != null;
    }

    boolean restoreReadFailed() {
        if (restoring == null) return false;
        restoring = null;
        g.toast(tr(R.string.ui_restore_status_unknown_check_permissions_and));
        return true;
    }

    // 系统确认只表示请求获准。只统计重新查到且已离开回收站的 URI。
    void reconcile(List<Media> library) {
        if (restoring == null) return;
        var pending = new HashSet<>(restoring);
        int total = pending.size(), restored = 0;
        restoring = null;
        boolean retry = "已删除".equals(g.album) && g.selection.active;
        if (retry) g.selection.clear();
        for (Media m : library) {
            if (!pending.remove(m.uri)) continue;
            if (!m.trash) restored++;
            else if (retry) g.selection.toggle(m);
        }
        int failed = total - restored - pending.size();
        String result = tr(R.string.ui_restored) + restored + tr(R.string.ui_item_unit);
        if (failed > 0) result += "，" + failed + tr(R.string.ui_not_restored);
        if (!pending.isEmpty()) result += "，" + pending.size() + tr(R.string.ui_could_not_be_verified_check_permissions);
        g.toast(result);
    }
}
