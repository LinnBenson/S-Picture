package io.todu.spicture;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.*;
import android.net.Uri;
import android.provider.MediaStore;

import java.util.*;

/** 批量写操作按提交时的选择快照执行，拒绝或启动失败时保留原选择。 */
final class BatchActions {
    static final int REQUEST = 54;
    private final Gallery g;
    private String success;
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
            g.startActivity(Intent.createChooser(intent, "分享"));
            if (items.get(0).remote != null) DownloadCache.shared(g, items);
        } catch (ActivityNotFoundException e) {
            g.toast("没有可用的分享应用");
        } catch (RuntimeException e) {
            g.toast("无法分享，请检查权限或减少选择数量");
        }
    }

    void restore() {
        if (!"已删除".equals(g.album)) return;
        submit(true, true);
    }

    void request(boolean trash) {
        if ("已删除".equals(g.album)) return;
        submit(trash, false);
    }

    private void submit(boolean trash, boolean restore) {
        if (success != null || restoring != null || g.selection.size() == 0) return;
        boolean favorite = !g.selection.allFavorite();
        var selected = g.selection.snapshot();
        if (selected.size() > 2000) {
            g.toast("每次最多处理 2000 项，请分批选择");
            return;
        }
        if (trash && !restore) {
            MediaManagement.confirmTrash(g, selected, () -> send(selected, true, false, false));
        } else send(selected, trash, restore, favorite);
    }

    private void send(List<Media> selected, boolean trash, boolean restore, boolean favorite) {
        if (success != null || restoring != null) return;
        var files = uris(selected);
        try {
            var resolver = g.getContentResolver();
            PendingIntent request =
                    trash
                            ? MediaStore.createTrashRequest(resolver, files, !restore)
                            : MediaStore.createFavoriteRequest(resolver, files, favorite);
            if (restore) restoring = files;
            else success = trash ? "已移入回收站" : favorite ? "已收藏" : "已取消收藏";
            g.startIntentSenderForResult(request.getIntentSender(), REQUEST, null, 0, 0, 0);
            if (trash && !restore) trashing = selected;
        } catch (SecurityException e) {
            restoring = null;
            success = null;
            g.toast("无法访问所选项目，请检查照片和视频权限");
        } catch (IntentSender.SendIntentException | RuntimeException e) {
            restoring = null;
            success = null;
            g.toast("无法提交操作，请检查所选项目或分批重试");
        }
    }

    void result(int code) {
        var trashed = trashing;
        trashing = List.of();
        String message = success;
        success = null;
        if (message == null && restoring == null) return;
        if (code != Activity.RESULT_OK) {
            restoring = null;
            g.toast("操作未获确认，已保留选择");
            return;
        }
        if (restoring != null) {
            g.reload();
            return;
        }
        g.discardLocal(trashed);
        g.toast(message);
        g.selection.clear();
        g.reload();
    }

    boolean restoring() {
        return restoring != null;
    }

    boolean restoreReadFailed() {
        if (restoring == null) return false;
        restoring = null;
        g.toast("无法核实恢复结果，请检查权限并刷新媒体库");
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
        String result = "已恢复 " + restored + " 项";
        if (failed > 0) result += "，" + failed + " 项未恢复";
        if (!pending.isEmpty()) result += "，" + pending.size() + " 项无法核实，请检查权限";
        g.toast(result);
    }
}
