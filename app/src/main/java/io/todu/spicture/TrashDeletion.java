package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.app.Activity;
import android.content.IntentSender;
import android.net.Uri;
import android.provider.MediaStore;

import java.util.*;
import java.util.function.Consumer;

/** 永久删除仅接受本机回收站的不可变快照。系统确认按批次请求，取消后不再提交。 */
final class TrashDeletion {
    static final int REQUEST = 55;
    private static final int LIMIT = 2000;
    private final Gallery g;
    private List<Media> targets = List.of();
    private int approved, submitted;
    private boolean busy;
    private MediaAccess access;
    private Viewer viewer;

    TrashDeletion(Gallery gallery) {
        g = gallery;
    }

    boolean busy() {
        return busy;
    }

    String clearLabel() {
        return g.access() == MediaAccess.FULL ? tr(R.string.ui_empty_trash) : tr(R.string.ui_empty_accessible_items);
    }

    void clear() {
        if (!start()) return;
        // 重新读取所有可访问卷，独立于网格分页、搜索结果、隐藏相册和当前排序。
        read(
                items -> {
                    var trash = new ArrayList<Media>();
                    for (Media item : items) if (item.trash) trash.add(item);
                    confirm(trash, true);
                });
    }

    void selected(List<Media> items) {
        if (start()) confirm(items, false);
    }

    private boolean start() {
        if (busy || !"已删除".equals(g.album)) return false;
        access = g.access();
        if (access == MediaAccess.NONE) {
            g.toast(tr(R.string.ui_no_media_access));
            return false;
        }
        busy = true;
        viewer = g.viewer;
        return true;
    }

    private void confirm(List<Media> items, boolean all) {
        if (items.isEmpty()) {
            finish(tr(R.string.ui_nothing_to_delete));
            return;
        }
        Set<Uri> unique = new HashSet<>();
        for (Media m : items) {
            if (!m.trash
                    || m.remote != null
                    || m.uri == null
                    || !"media".equals(m.uri.getAuthority())
                    || !unique.add(m.uri)) {
                finish(tr(R.string.ui_content_changed_refresh_and_try_again));
                return;
            }
        }
        targets = List.copyOf(items);
        int total = targets.size();
        String text = tr(R.string.ui_permanently_delete) + total + tr(R.string.ui_items_this_cannot_be_undone);
        if (all && access != MediaAccess.FULL) text += tr(R.string.ui_trash_access_note);
        if (total > LIMIT) text += tr(R.string.ui_trash_batch_prefix) + ((total - 1) / LIMIT + 1) + tr(R.string.ui_batches);
        g.dangerPrompt(
                all ? clearLabel() : tr(R.string.ui_delete_permanently_question),
                g.label(text, 16, false),
                tr(R.string.ui_delete_permanently),
                () -> {
                    verifyNext();
                    return true;
                },
                () -> finish(null));
    }

    private void verifyNext() {
        read(
                items -> {
                    var trash = new HashMap<Uri, Media>();
                    for (Media m : items) if (m.trash) trash.put(m.uri, m);
                    var files = new ArrayList<Uri>();
                    for (int i = approved; i < Math.min(approved + LIMIT, targets.size()); i++) {
                        Media original = targets.get(i), now = trash.get(original.uri);
                        if (now == null
                                || original.size != now.size
                                || original.time != now.time
                                || !original.name.equals(now.name)) {
                            finish(tr(R.string.ui_content_changed_deletion_stopped));
                            return;
                        }
                        files.add(original.uri);
                    }
                    try {
                        var request = MediaStore.createDeleteRequest(g.getContentResolver(), files);
                        submitted = files.size();
                        g.startIntentSenderForResult(
                                request.getIntentSender(), REQUEST, null, 0, 0, 0);
                    } catch (SecurityException denied) {
                        finish(tr(R.string.ui_no_permission_to_delete));
                    } catch (IntentSender.SendIntentException | RuntimeException failure) {
                        finish(tr(R.string.ui_could_not_request_deletion));
                    }
                });
    }

    private void read(Consumer<List<Media>> next) {
        g.io.execute(
                () -> {
                    List<Media> items;
                    try {
                        items = Media.read(g.getContentResolver(), "external", null);
                    } catch (RuntimeException e) {
                        items = null;
                    }
                    var result = items;
                    g.runOnUiThread(
                            () -> {
                                if (g.isDestroyed() || g.isFinishing()) return;
                                if (result == null
                                        || g.access() != access
                                        || viewer != g.viewer
                                        || !"已删除".equals(g.album)) finish(tr(R.string.ui_cannot_verify_selection_deletion_stopped));
                                else next.accept(result);
                            });
                });
    }

    void result(int code) {
        if (!busy || submitted == 0) return;
        if (code != Activity.RESULT_OK) {
            finish(tr(R.string.ui_delete_canceled));
            return;
        }
        approved += submitted;
        submitted = 0;
        if (approved < targets.size()) verifyNext();
        else finish(null);
    }

    private void finish(String message) {
        if (message != null) g.toast(message);
        if (approved == 0) {
            reset();
            g.updates.resume();
            return;
        }
        submitted = 0;
        verifying = true;
        if (viewer != null && g.viewer == viewer) viewer.close();
        g.reload();
    }

    boolean checking() {
        return busy && approved > 0 && submitted == 0 && verifying;
    }

    private boolean verifying;

    void failedRead() {
        if (!checking()) return;
        reset();
        g.toast(tr(R.string.ui_delete_status_unknown_refresh_trash));
    }

    void reconcile(List<Media> library) {
        if (!checking()) return;
        var requested = new HashSet<Uri>();
        for (int i = 0; i < approved; i++) requested.add(targets.get(i).uri);
        boolean retry = "已删除".equals(g.album) && g.selection.active;
        if (retry) g.selection.clear();
        int remaining = 0;
        var scope = new HashSet<Uri>();
        for (var m : targets) scope.add(m.uri);
        for (var m : library) {
            if (requested.remove(m.uri)) remaining++;
            if (retry && m.trash && scope.contains(m.uri)) g.selection.toggle(m);
        }
        var deleted = new java.util.ArrayList<Media>();
        for (int i = 0; i < approved; i++)
            if (requested.contains(targets.get(i).uri)) deleted.add(targets.get(i));
        g.discardLocal(deleted);
        String result =
                access == MediaAccess.FULL && g.access() == access
                        ? tr(R.string.ui_deleted) + (approved - remaining) + tr(R.string.ui_item_unit)
                        : tr(R.string.ui_approved) + approved + tr(R.string.ui_items_limited_access_prevented_full_verification);
        if (remaining > 0) result += "，" + remaining + tr(R.string.ui_not_deleted);
        if (approved < targets.size()) result += "，" + (targets.size() - approved) + tr(R.string.ui_not_submitted);
        reset();
        g.toast(result);
    }

    private void reset() {
        busy = verifying = false;
        approved = submitted = 0;
        targets = List.of();
        viewer = null;
    }
}
