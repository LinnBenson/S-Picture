package io.todu.spicture;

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
        return g.access() == MediaAccess.FULL ? "清空回收站" : "清空可访问项";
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
            g.toast("没有媒体访问权限");
            return false;
        }
        busy = true;
        viewer = g.viewer;
        return true;
    }

    private void confirm(List<Media> items, boolean all) {
        if (items.isEmpty()) {
            finish("没有可删除的项目");
            return;
        }
        Set<Uri> unique = new HashSet<>();
        for (Media m : items) {
            if (!m.trash
                    || m.remote != null
                    || m.uri == null
                    || !"media".equals(m.uri.getAuthority())
                    || !unique.add(m.uri)) {
                finish("项目已变化，请刷新后重试");
                return;
            }
        }
        targets = List.copyOf(items);
        int total = targets.size();
        String scope = all ? "回收站中本应用可访问的全部" : viewer == null ? "已选的" : "当前的";
        String text = "将彻底删除" + scope + " " + total + " 项照片和视频，删除后无法恢复。";
        if (all && access != MediaAccess.FULL) text += "\n当前权限受限，其他项目不会删除。";
        if (total > LIMIT) text += "\n分 " + ((total - 1) / LIMIT + 1) + " 批确认，取消不影响已完成的批次。";
        g.prompt(
                all ? clearLabel() : "删除确认",
                g.label(text, 16, false),
                "彻底删除",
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
                            finish("项目已变化，已停止删除");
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
                        finish("没有删除权限");
                    } catch (IntentSender.SendIntentException | RuntimeException failure) {
                        finish("无法提交删除请求");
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
                                        || !"已删除".equals(g.album)) finish("无法核实删除范围，已停止");
                                else next.accept(result);
                            });
                });
    }

    void result(int code) {
        if (!busy || submitted == 0) return;
        if (code != Activity.RESULT_OK) {
            finish("已取消删除");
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
        g.toast("无法核实删除结果，请刷新回收站");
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
                        ? "已删除 " + (approved - remaining) + " 项"
                        : "已获准 " + approved + " 项，权限受限，无法完全核实";
        if (remaining > 0) result += "，" + remaining + " 项未删除";
        if (approved < targets.size()) result += "，" + (targets.size() - approved) + " 项未提交";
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
