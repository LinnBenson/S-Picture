package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;

import androidx.recyclerview.widget.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public class Gallery extends Screen {
    List<Media> all = List.of(), photos = new ArrayList<>();
    private LibrarySnapshot snapshot;
    private HomePreview homePreview;
    volatile LivePairs livePairs = new LivePairs(List.of());
    Map<String, List<Media>> albums = new LinkedHashMap<>();
    String album;
    final GallerySearch search = new GallerySearch(this);
    boolean tab, flow;
    final AlbumQr albumQr = new AlbumQr(this);
    private boolean settingsVisible;
    private SettingsPage settingsPage;
    private BackMotion backMotion;
    private boolean started;

    View backPage() {
        if (search.active() || fullscreen != null && fullscreen.isHidden()) return null;
        if (settingsVisible) return settingsPage == null ? null : settingsPage.backPane();
        return album != null || inMore || tab ? listBody : null;
    }

    private void resetBackMotion() {
        if (Build.VERSION.SDK_INT >= 34 && backMotion != null) backMotion.reset();
    }

    boolean foreground() {
        return started;
    }

    // 小窗可在 Activity 退到后台后继续播放，最后一个阅读者退出才恢复后台任务。
    void updateReadPriority() {
        BackupJob.browsing(this, floatingViewer != null && floatingViewer.videoServer != null
                || started && (net.readingAlbum != null || viewer != null && viewer.m != null && viewer.m.remote != null));
    }

    // 在详情页创建播放器之前撤销列表订阅，不等被遮挡的网格再次绘制。
    void updatePreviewVisibility() {
        updateReadPriority();
        boolean visible = started && !settingsVisible && viewer == null;
        net.previews.listVisible(visible);
        if (grid != null && grid.getAdapter() instanceof Tiles tiles) {
            if (visible) tiles.refreshViewport();
            else tiles.suspendVisible();
        }
    }
    private static final int APP_SETTINGS = 70;
    int level, epoch;
    int previousView, previousLevel = -1;
    RecyclerView grid;
    private FullscreenBrowse fullscreen;
    final RecentPhotos recent = new RecentPhotos(this);
    final ThumbnailStore thumbnails = new ThumbnailStore(this);
    final LibraryUpdates updates = new LibraryUpdates(this);
    // 只缓存缺少索引尺寸的封面比例，返回相册时可直接按原高度排版。
    CoverRatios coverRatios;
    // 从隐藏相册返回时，先回到“更多”，两层相册列表各自保留滚动位置。
    boolean inMore;
    private final AlbumAnchor albumAnchor = new AlbumAnchor();
    private final AlbumAnchor moreAnchor = new AlbumAnchor();
    private final Map<Integer, PhotoAnchor> photoPositions = new HashMap<>();
    private int currentPhotoLayout = -1;
    final Vault vault = new Vault(this);
    final AlbumPreviews generating = new AlbumPreviews(this);
    final Selection selection = new Selection();
    BackupRelease release;
    final TrashDeletion deletion = new TrashDeletion(this);
    final BatchActions batch = new BatchActions(this);
    SelectionBar selectionBar;
    private LinearLayout listBody;
    private android.animation.ObjectAnimator outgoingTab;

    // 松手后只保留旧正文的退出绘制，导航栏和触摸都交给新页面。
    private boolean transitionTab(View previous, int direction) {
        if (outgoingTab != null) outgoingTab.cancel();
        if (direction == 0 || !(previous instanceof TabBody)
                || !(previous.getParent() instanceof View shell) || shell.getParent() != root
                || previous.getWidth() == 0 || !android.animation.ValueAnimator.areAnimatorsEnabled()) return false;
        previous.animate().cancel();
        shell.setBackgroundColor(BG);
        shell.setClipBounds(new android.graphics.Rect(previous.getLeft(), previous.getTop(),
                previous.getRight(), previous.getBottom()));
        var host = root;
        if (shell instanceof FrostedShell glass) exitingTab = glass;
        host.startViewTransition(shell);
        host.removeView(shell);
        outgoingTab = android.animation.ObjectAnimator.ofPropertyValuesHolder(shell,
                android.animation.PropertyValuesHolder.ofFloat(View.TRANSLATION_X, -direction * PageMotion.distance(this) * 2),
                android.animation.PropertyValuesHolder.ofFloat(View.ALPHA, 0f));
        outgoingTab.addUpdateListener(frame -> host.invalidate());
        outgoingTab.setDuration(PageMotion.duration(this));
        outgoingTab.setInterpolator(PageMotion.EASE);
        outgoingTab.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (exitingTab == shell) exitingTab = null;
                host.endViewTransition(shell);
                host.invalidate();
                if (outgoingTab == animation) outgoingTab = null;
            }
        });
        outgoingTab.start();
        return true;
    }

    private View listNavigation;
    private boolean keyboardVisible;
    private View hiddenSearchNav;

    // 搜索时键盘占用导航区域。多选有独立操作栏，退出输入法不能提前恢复导航。
    @Override void keyboardChanged(boolean visible) {
        keyboardVisible = visible;
        if (visible && fullscreen != null) fullscreen.show();
        if (visible && listNavigation != null && !selection.active && search.active()) {
            hiddenSearchNav = listNavigation;
            hiddenSearchNav.setVisibility(View.GONE);
        } else if (!visible && hiddenSearchNav != null) {
            if (hiddenSearchNav == listNavigation && !selection.active) hiddenSearchNav.setVisibility(View.VISIBLE);
            hiddenSearchNav = null;
        }
    }
    private Parcelable albumPosition;
    private String renderedAlbum, renderedFolder;
    volatile int albumEpoch;
    Viewer viewer, floatingViewer;
    Network net;
    AlbumSecurity security;
    ImageView orderIcon;
    final Set<AppSheet> securitySheets = new HashSet<>();
    AlbumTransfer folderTransfer;
    AlbumAccess.Request directoryRequest;
    Runnable approved;
    int anchor = -1;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        coverRatios = new CoverRatios(this);
        thumbnails.restoreLimit(prefs);
        settingsVisible = b != null && b.getBoolean("settings");
        if (settingsVisible) {
            settingsPage = new SettingsPage(this);
            settingsPage.restore(b);
        }
        tab = b != null && b.getBoolean("albums");
        inMore = tab && b.getBoolean("more");
        if (!(this instanceof ShareReceiver)) AvifPreview.install(this);
        security = new AlbumSecurity(this);
        net = new Network(this);
        if (!(this instanceof ShareReceiver)) AddressRoutes.start(this, b != null);
        flow = prefs.getBoolean("flow", true);
        level = prefs.getInt("timelineLevel", 2);
        previousView = flow ? 1 : 0;
        if (Build.VERSION.SDK_INT >= 34 && !(this instanceof ShareReceiver)) {
            backMotion = new BackMotion(this);
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, backMotion);
        } else if (Build.VERSION.SDK_INT >= 33)
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::onBackPressed);
        // 分享入口只需要相册名称和传输服务，不启动媒体网格和全库扫描。
        if (this instanceof ShareReceiver) return;
        homePreview = new HomePreview(this);
        if (!allowed() && !prefs.contains("asked")) ask();
        else reload();
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    MediaAccess access() {
        int sdk = Build.VERSION.SDK_INT;
        return MediaAccess.resolve(
                sdk,
                sdk < 33 && granted("android.permission.READ_EXTERNAL_STORAGE"),
                sdk >= 33 && granted("android.permission.READ_MEDIA_IMAGES"),
                sdk >= 33 && granted("android.permission.READ_MEDIA_VIDEO"),
                sdk >= 34 && granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"));
    }

    boolean allowed() {
        return access() != MediaAccess.NONE;
    }

    void ask() {
        prefs.edit().putBoolean("asked", true).apply();
        requestPermissions(
                Build.VERSION.SDK_INT < 33
                        ? new String[] {"android.permission.READ_EXTERNAL_STORAGE"}
                        : Build.VERSION.SDK_INT == 33
                                ? new String[] {
                                    "android.permission.READ_MEDIA_IMAGES",
                                    "android.permission.READ_MEDIA_VIDEO"
                                }
                                : new String[] {
                                    "android.permission.READ_MEDIA_IMAGES",
                                    "android.permission.READ_MEDIA_VIDEO",
                                    "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
                                },
                1);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("settings", settingsVisible);
        if (settingsVisible && settingsPage != null) settingsPage.save(state);
        state.putBoolean("albums", tab);
        state.putBoolean("more", inMore);
    }

    @Override
    public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        if (r == AlbumQr.CAMERA) {
            if (g.length > 0 && g[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) albumQr.scan();
            else toast(tr(R.string.qr_camera));
            return;
        }
        if (r == BackupRelease.LOCATION) {
            if (release != null) {
                if (MediaManagement.originalAllowed(this)) release.start();
                else {
                    release.finish();
                    toast(tr(R.string.ui_original_photos_are_needed_to_verify));
                }
            }
            return;
        }
        if (r == MediaManagement.LOCATION) {
            MediaManagement.refresh(this);
            if (g.length == 0 || g[0] != android.content.pm.PackageManager.PERMISSION_GRANTED)
                toast(tr(R.string.ui_location_access_denied_changes_may_still));
            return;
        }
        if (r == Vault.LOCATION) {
            vault.locationResult();
            return;
        }
        if (r == PhotoEditor.LOCATION) {
            if (viewer != null && viewer.editor != null)
                viewer.editor.locationResult(g.length > 0 && g[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
            return;
        }
        if (r != 1) return;
        if (Backup.enabled(prefs)) BackupJob.request(this);
        MediaAccess state = access();
        if (settingsVisible || state == MediaAccess.NONE)
            toast(state == MediaAccess.NONE ? tr(R.string.ui_allow_photo_and_video_access_in) : tr(state.label));
        reload();
    }

    void reload() {
        reload(false);
    }

    void reloadChanges() {
        reload(false, snapshot);
    }

    void reload(boolean notify) {
        reload(notify, null);
    }

    // 预览只填充照片页，不把不完整的列表交给增量同步、相册排序或缓存清理。
    private void showHomePreview(int token, List<Media> first, Set<String> locked) {
        if (token != epoch || isDestroyed() || root.getChildCount() != 0 || tab || settingsVisible
                || album != null || viewer != null || access() != MediaAccess.FULL
                || !locked.equals(security.lockedAlbums())) return;
        all = first;
        livePairs = new LivePairs(first);
        render();
    }

    private void reload(boolean notify, LibrarySnapshot previous) {
        if (browsingNetwork()) {
            deferredReload = true;
            return;
        }
        updates.cancelPending();
        updates.listen();
        int token = ++epoch;
        boolean preserveWaterfall = (previous != null || deferredReload || notify)
                && grid != null && grid.getAdapter() instanceof Tiles tiles && tiles.water;
        LibrarySnapshot baseline = preserveWaterfall ? snapshot : null;
        deferredReload = false;
        refreshing = notify;
        RecyclerView source = grid;
        boolean initial = root.getChildCount() == 0;
        if (initial) {
            background(BG);
            io.execute(thumbnails::open);
            io.execute(() -> coverRatios.prepare(this));
        }
        var locked = security.lockedAlbums();
        var permission = access();
        boolean preview = initial && !tab && !settingsVisible && album == null && permission == MediaAccess.FULL;
        io.execute(
                () -> {
                    LibrarySnapshot loaded;
                    Map<String, List<Media>> groups;
                    try {
                        Map<String, LibrarySnapshot.Stamp> stamps = permission == MediaAccess.FULL
                                ? LibrarySnapshot.stamps(this) : Map.of();
                        List<Media> first = preview ? homePreview.read(stamps, locked) : List.of();
                        if (!first.isEmpty()) runOnUiThread(() -> showHomePreview(token, first, locked));
                        loaded = LibrarySnapshot.read(this, previous, stamps);
                        loaded.reusePreview(first);
                        if (loaded == previous) {
                            runOnUiThread(() -> {
                                if (token == epoch && !isDestroyed() && permission != access()) reload();
                            });
                            return;
                        }
                        if (baseline != null && (previous == null || permission != MediaAccess.FULL))
                            loaded.reuseUnchanged(baseline);
                        groups = loaded.group(locked);
                    } catch (Exception e) {
                        runOnUiThread(
                                () -> {
                                    if (token != epoch || isDestroyed()) return;
                                    if (notify
                                            && source != null
                                            && source.getParent() instanceof PullRefresh pull)
                                        pull.finish(false);
                                    refreshing = false;
                                    if (deletion.checking()) deletion.failedRead();
                                    else if (!batch.restoreReadFailed()) toast(tr(R.string.ui_cannot_read_media_check_permissions));
                                    if (snapshot == null && !all.isEmpty() && viewer == null && !selection.active) {
                                        all = List.of();
                                        livePairs = new LivePairs(all);
                                        render();
                                    } else if (root.getChildCount() == 0) render();
                                    else updates.resume();
                                });
                        return;
                    }
                    var result = loaded.items();
                    var pairs = new LivePairs(result);
                    pairs.refresh(result, livePairs);
                    Runnable apply =
                            () -> {
                                if (token != epoch || isDestroyed()) return;
                                refreshing = false;
                                if (previous != null && !canAutoRefresh()) {
                                    updates.defer();
                                    return;
                                }
                                // 大图、多选和网络浏览仍持有旧媒体对象，退出后再读取最新状态。
                                if (viewer != null
                                        || browsingNetwork()
                                        || (selection.active
                                                && !batch.restoring()
                                                && !deletion.checking())
                                        || (source != grid && !initial)) {
                                    deferredReload = true;
                                    // 读取期间若已切到另一个本地列表，切换时的恢复回调已经过去。
                                    if (source != grid && canAutoRefresh()) resumeLibrary();
                                    return;
                                }
                                if (permission != access() || !locked.equals(security.lockedAlbums())) {
                                    reload();
                                    return;
                                }
                                boolean extending = preview && snapshot == null && !all.isEmpty() && !tab && album == null;
                                boolean incremental = (extending || preserveWaterfall && source == grid)
                                        && !selection.active && !deletion.checking() && !batch.restoring();
                                snapshot = loaded;
                                deletion.reconcile(result);
                                batch.reconcile(result);
                                recent.clear();
                                all = result;
                                livePairs = pairs;
                                boolean full = access() == MediaAccess.FULL;
                                thumbnails.schedule(io, "local", result, full);
                                albums = groups;
                                if (!incremental || !refreshWaterfall()) render();
                                // 增量路径不重建网格，也要接续刷新期间积累的媒体通知。
                                else updates.resume();
                                if (!tab && !settingsVisible && album == null && permission == MediaAccess.FULL)
                                    homePreview.save(loaded, search.filtering() ? visibleMedia() : photos);
                            };
                    runOnUiThread(
                            () -> {
                                if (token != epoch || isDestroyed()) return;
                                if (notify
                                        && source != null
                                        && source.getParent() instanceof PullRefresh pull
                                        && grid == source) {
                                    pull.finish(true);
                                    new Handler(Looper.getMainLooper()).postDelayed(apply, 480);
                                } else apply.run();
                            });
                });
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        root.requestApplyInsets();
        if (this instanceof ShareReceiver) return;
        if (floatingViewer != null) floatingViewer.floating.resize();
        resetBackMotion();
        if (viewer == null && !net.active) render();
        else if (viewer != null) viewer.resized = true;
    }

    @Override
    // Android 13 起在 onCreate 注册系统返回回调，旧版系统仍使用此入口。
    @android.annotation.SuppressLint("GestureBackNavigation")
    public void onBackPressed() {
        if (fullscreen != null && fullscreen.show()) return;
        if (settingsVisible) {
            if (settingsPage != null && settingsPage.back()) return;
            settingsVisible = false;
            render();
            return;
        }
        if (selection.active) {
            finishSelection();
            return;
        }
        if (viewer != null) {
            if (viewer.editor != null) viewer.editor.back();
            else if (!viewer.dismissInfo()) viewer.transition.back();
            return;
        }
        if (search.active()) {
            search.close();
            return;
        }
        if (net.active) {
            net.back();
            return;
        }
        if (album != null) {
            if (vault.open()) vault.leave();
            if (album.startsWith("net:")) {
                if (net.upFolder()) return;
                net.close();
                albums.remove(album);
            }
            album = null;
        } else if (inMore) inMore = false;
        else if (tab) tab = false;
        else {
            finish();
            return;
        }
        render();
    }

    // 仅在前台定时清理，切后台后不唤醒进程。
    private final Runnable downloadTrim = () -> {
        if (!io.isShutdown()) io.execute(() -> DownloadCache.trim(this, 0));
    };
    private final java.util.concurrent.atomic.AtomicBoolean trimPending = new java.util.concurrent.atomic.AtomicBoolean();

    // 连续翻页或批量分享后合并目录遍历，避免每个原件都扫描一次磁盘。
    void scheduleDownloadTrim() {
        if (trimPending.compareAndSet(false, true)) root.postDelayed(() -> {
            trimPending.set(false);
            downloadTrim.run();
        }, 2000);
    }
    private final Runnable cacheSweep = new Runnable() {
        @Override public void run() {
            if (!started || io.isShutdown()) return;
            io.execute(() -> {
                long delay = CacheCleanup.sweep(Gallery.this, net);
                DownloadCache.recover(Gallery.this);
                runOnUiThread(() -> {
                    if (!started || isDestroyed()) return;
                    root.removeCallbacks(this);
                    root.postDelayed(this, delay);
                });
            });
        }
    };

    @Override
    protected void onRestart() {
        super.onRestart();
        // 从后台回到前台不会重新创建界面。只刷新新连接的选择，保留正在浏览的会话。
        if (!(this instanceof ShareReceiver)) AddressRoutes.start(this, false);
    }

    @Override
    protected void onStart() {
        super.onStart();
        VaultReadCopy.check(getApplicationContext());
        if (this instanceof ShareReceiver) return;
        if (prefs.contains(Backup.TARGET)) root.post(() -> BackupJob.ensure(getApplicationContext()));
        root.postDelayed(cacheSweep, 3000);
        started = true;
        updates.start();
        root.post(generating::restore);
        updatePreviewVisibility();
        net.setScanVisible(true);
        if (viewer != null) {
            viewer.videoBackground(false);
            viewer.resumeNeighbors();
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            recent.clear();
            if (viewer != null) viewer.pauseNeighbors();
            if (viewer != null) viewer.trimVideo();
            if (floatingViewer != null) floatingViewer.trimVideo();
            if (net != null && net.server != null) net.server.releaseBuffers();
        }
    }

    @Override
    protected void onStop() {
        albumQr.close();
        resetBackMotion();
        started = false;
        updates.stop();
        if (viewer != null) {
            viewer.pauseNeighbors();
            viewer.videoBackground(true);
        }
        updatePreviewVisibility();
        root.removeCallbacks(cacheSweep);
        coverRatios.flush();
        security.stop();
        for (var sheet : List.copyOf(securitySheets)) sheet.cancel();
        // 只关闭含受保护凭据的配置页，保留当前相册、滚动位置和播放器。
        net.pauseForm();
        recent.clear();
        net.setScanVisible(false);
        super.onStop();
    }

    boolean canAutoRefresh() {
        return started && floatingViewer == null && !deletion.busy()
                && !refreshing
                && (grid == null || grid.getScrollState() == RecyclerView.SCROLL_STATE_IDLE)
                && !settingsVisible
                && !selection.active
                && viewer == null
                && !browsingNetwork();
    }

    @Override
    protected void onResume() {
        super.onResume();
        BackupTrash.resume(this);
        if (settingsVisible && settingsPage != null) settingsPage.refreshPermissions();
        if (viewer != null) viewer.floating.resume();
    }

    @Override
    protected void onPause() {
        dragSelection.stop();
        if (viewer != null && !viewer.floating.active()) viewer.pause();
        BackupTrash.pause(this);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (outgoingTab != null) outgoingTab.cancel();
        if (release != null) release.finish();
        generating.shutdown();
        albumEpoch++;
        if (viewer != null) viewer.stop();
        if (floatingViewer != null) floatingViewer.stop();
        net.close();
        var target = net.uploadServer;
        if (target != null) new Thread(() -> {
            synchronized (target) {
                target.close();
            }
        }).start();
        if (vault.open()) vault.leave();
        BackupJob.browsing(this, false);
        net.previews.shutdown();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == BackupTrash.REQUEST) {
            BackupTrash.result(this, result == RESULT_OK);
            return;
        }
        if (request == AlbumAccess.REQUEST) {
            AlbumAccess.result(this, result == RESULT_OK ? data : null);
            return;
        }
        if (request == AlbumScan.PICK_DIRECTORY) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                AlbumScan.selected(this, data.getData(), () -> {
                    if (isDestroyed() || !allowed()) return;
                    deferredReload = true;
                    resumeLibrary();
                });
            }
            return;
        }
        if (request == AlbumTransfer.PICK_FOLDER) {
            var pending = folderTransfer;
            folderTransfer = null;
            if (pending != null && result == RESULT_OK && data != null && data.getData() != null)
                pending.toFolder(data.getData());
            return;
        }
        if (request == MediaManagement.REVIEW) return;
        if (request == MediaManagement.SETTINGS) {
            MediaManagement.returned(this);
            return;
        }
        if (request == PhotoReplacement.REQUEST) {
            if (viewer != null && viewer.editor != null) viewer.editor.permission(result);
            return;
        }
        if (request == FloatingVideo.REQUEST) return;
        if (request == APP_SETTINGS) {
            toast(tr(access().label));
            reload();
            return;
        }
        if (request == BackupRelease.REQUEST) {
            if (release != null) release.result(result == RESULT_OK);
            if (result == RESULT_OK) reload();
            return;
        }
        if (request == TrashDeletion.REQUEST) {
            deletion.result(result);
            return;
        }
        if (request == BatchActions.REQUEST) {
            batch.result(result);
            return;
        }
        if (net.keys.result(request, result, data) || net.coverResult(request, result, data)) return;
        Runnable action = approved;
        approved = null;
        if (result == RESULT_OK && action != null) action.run();
    }

    // 系统确认收藏操作后，各相册共享同一媒体对象，无需重新查询或重建大图。
    void favoriteChanged(Media item, boolean value) {
        boolean filtered = "收藏".equals(album);
        int removed = filtered ? photos.indexOf(item) : -1;
        var result = Favorites.apply(item, value, albums.get("收藏"), photos, removed);
        if (security.locked(item.path)) albums.get("收藏").remove(item);
        if (viewer == null) {
            render();
            return;
        }
        switch (result) {
            case KEEP -> viewer.updateFavorite();
            case NEXT -> {
                if (viewer.m == item)
                    viewer.index = Favorites.nextIndex(viewer.index, photos.size());
                else viewer.index = photos.indexOf(viewer.m);
                ((Tiles) grid.getAdapter()).favoriteRemoved(removed);
                viewer.show();
            }
            case EMPTY -> {
                viewer.close();
                render();
            }
        }
    }

    void appSettings() {
        try {
            startActivityForResult(
                    new Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())),
                    APP_SETTINGS);
        } catch (ActivityNotFoundException e) {
            toast(tr(R.string.ui_check_s_picture_permissions_in_system));
        }
    }

    void manageMedia() {
        MediaAccess state = access();
        if (state == MediaAccess.FULL) {
            appSettings();
            return;
        }
        if (state.limited()) {
            choose(
                    tr(state.label),
                    new String[] {tr(R.string.ui_select_photos_and_videos), tr(R.string.ui_system_permissions)},
                    menuIcons(R.drawable.ic_photos, R.drawable.ic_settings),
                    i -> {
                        if (i == 0) ask();
                        else appSettings();
                    });
            return;
        }
        boolean retry =
                Build.VERSION.SDK_INT < 33
                        ? shouldShowRequestPermissionRationale(
                                "android.permission.READ_EXTERNAL_STORAGE")
                        : shouldShowRequestPermissionRationale(
                                        "android.permission.READ_MEDIA_IMAGES")
                                || shouldShowRequestPermissionRationale(
                                        "android.permission.READ_MEDIA_VIDEO");
        if (prefs.contains("asked") && !retry) {
            appSettings();
        } else {
            choose(
                    tr(state.label),
                    new String[] {tr(R.string.ui_allow_photo_and_video_access), tr(R.string.ui_system_permissions)},
                    menuIcons(R.drawable.ic_photos, R.drawable.ic_settings),
                    i -> {
                        if (i == 0) ask();
                        else appSettings();
                    });
        }
    }

    void navigate(boolean albumsTab) {
        settingsVisible = false;
        tab = albumsTab;
        inMore = false;
        album = null;
        render();
    }

    void navigationSurface() {
        surfaces(selection.active ? SURFACE : 0);
    }

    private void scrollCurrentToTop() {
        if (settingsVisible) {
            if (settingsPage != null) settingsPage.scrollToTop();
            return;
        }
        if (grid == null) return;
        grid.stopScroll();
        if (!grid.canScrollVertically(-1)) return;
        RecyclerView list = grid;
        var layout = list.getLayoutManager();
        if (layout == null) return;
        View first = layout.findViewByPosition(0);
        if (first != null) {
            int distance = list.getPaddingTop() - layout.getDecoratedTop(first);
            if (distance > 0) animateToTop(list, distance);
            return;
        }
        // 远距离先按首行重新分列，在绘制前预留半屏滚动距离，避免逐屏加载缩略图。
        if (layout instanceof StaggeredGridLayoutManager flow) flow.scrollToPositionWithOffset(0, 0);
        else if (layout instanceof GridLayoutManager timeline) timeline.scrollToPositionWithOffset(0, 0);
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        androidx.core.view.OneShotPreDrawListener.add(list, () -> {
            if (list != grid || list.getLayoutManager() != layout || !list.canScrollVertically(1)) return;
            int distance = list.getHeight() / 2;
            list.scrollBy(0, distance);
            animateToTop(list, distance);
        });
    }

    private void animateToTop(RecyclerView list, int distance) {
        if (android.animation.ValueAnimator.areAnimatorsEnabled())
            list.smoothScrollBy(0, -distance, new android.view.animation.DecelerateInterpolator(), 300);
        else list.scrollBy(0, -distance);
    }

    // 标题占满两侧按钮之间的空间，按钮继续单独处理点击。
    LinearLayout scrollableHeader(String name, Runnable back, Runnable toTop) {
        var row = bar(name, back);
        View title = row.getChildAt(back == null ? 0 : 1);
        title.setSoundEffectsEnabled(false);
        title.setOnClickListener(doubleTap(v -> {
            taps.tap(v);
            toTop.run();
        }));
        return row;
    }

    // 每个标题和选中的导航项独立计时，切页或交替点击不会触发回顶。
    private View.OnClickListener doubleTap(View.OnClickListener action) {
        return new View.OnClickListener() {
            private long lastTap;

            @Override public void onClick(View view) {
                long now = SystemClock.uptimeMillis();
                if (lastTap != 0 && now - lastTap <= ViewConfiguration.getDoubleTapTimeout()) {
                    lastTap = 0;
                    action.onClick(view);
                } else lastTap = now;
            }
        };
    }

    private int renderedTab = -1;
    private SlidingRail navigationRail;
    private record NavItem(LinearLayout cell, ImageView icon, View marker) {}
    private final NavItem[] navItems = new NavItem[3];

    private int activeTab() {
        return settingsVisible ? 2 : tab ? 1 : 0;
    }

    private void updateTab(int n) {
        var item = navItems[n];
        boolean selected = n == activeTab();
        int ink = selected ? BLUE : MUTED;
        tint(item.icon, ink);
        item.cell.setSelected(selected);
        if (selected) navigationRail.select(item.marker);
        taps.bind(item.cell, selected ? doubleTap(v -> scrollCurrentToTop()) : v -> selectTab(n));
    }

    boolean canSwipeTabs() {
        return !selection.active && viewer == null && !net.active && album == null && !inMore
                && (!settingsVisible || settingsPage != null && settingsPage.atRoot());
    }

    // 手势和导航点击走同一条路径，复用滚动位置、预览暂停和导航指示器。
    void selectTab(int index) {
        if (index < 0 || index >= navItems.length || index == activeTab()) return;
        if (index == 2) {
            settingsVisible = true;
            render();
        } else navigate(index == 1);
    }

    private View nav(int previous) {
        // 切页时沿用同一组按钮，选中标记从上次的位置滑向新标签。
        if (previous >= 0 && previous != activeTab() && navigationRail != null) {
            if (navigationRail.getParent() instanceof ViewGroup parent) parent.removeView(navigationRail);
            navigationRail.setVisibility(View.VISIBLE);
            updateTab(previous);
            updateTab(activeTab());
            return navigationRail;
        }
        var rail = new SlidingRail(this, BLUE, 2, true);
        navigationRail = rail;
        pad(rail, 16, 3);
        for (int i = 0; i < 3; i++) {
            LinearLayout cell = box(false);
            cell.setGravity(CENTER);
            String name = new String[] {tr(R.string.ui_photos_tab), tr(R.string.ui_albums_tab), tr(R.string.ui_settings)}[i];
            ImageView icon = new ImageView(this);
            icon(
                    icon,
                    new int[] {R.drawable.ic_photos, R.drawable.ic_albums, R.drawable.ic_settings}
                            [i]);
            feedback(cell, 24, BLUE);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            // 图标保持同一基线，选中标记不参与图标的居中计算。
            var mark = new FrameLayout(this);
            mark.addView(icon, new FrameLayout.LayoutParams(
                    dp(ACTION_ICON_SIZE), dp(ACTION_ICON_SIZE), CENTER));
            navItems[i] = new NavItem(cell, icon, mark);
            cell.addView(mark, dp(52), dp(50));
            selectable(cell);
            cell.setContentDescription(name);
            updateTab(i);
            var slot = new FrameLayout(this);
            slot.addView(cell, new FrameLayout.LayoutParams(-1, dp(50), CENTER));
            pad(slot, 3, 0);
            flex(rail, slot);
        }
        return rail;
    }

    boolean hidden(String key) {
        return prefs.getBoolean("hide:" + key, VaultReadCopy.PATH.equals(key));
    }

    String title(String key) {
        // 内置相册的键需要跨语言保持稳定，用户设置的名称始终按原文显示。
        if ("收藏".equals(key)) return tr(R.string.ui_favorites);
        if ("更多".equals(key)) return tr(R.string.ui_more);
        if ("已删除".equals(key)) return tr(R.string.ui_recently_deleted);
        if (VaultStore.TITLE.equals(key)) return tr(R.string.ui_encrypted_album);
        if (key.startsWith("net:")) {
            String name = prefs.getString("albumName:" + key, null);
            return name != null ? name : networkDefault(key);
        }
        var list = albums.get(key);
        if (!key.contains("/") || list == null || list.isEmpty()) return key;
        return prefs.getString("albumName:" + key, list.get(0).folder);
    }

    private String networkDefault(String key) {
        return prefs.getString("albumDefault:" + key, key.substring(4));
    }

    boolean networkNameTaken(String name, String except) {
        for (String key : prefs.getAll().keySet())
            if (key.startsWith("net:") && !key.equals(except) && title(key).equals(name)) return true;
        return false;
    }

    // 保持路径作为相册标识，名称变化不会影响文件、排序、封面和相册锁。
    private void renameAlbum(String path) {
        var items = albums.get(path);
        boolean remote = path.startsWith("net:");
        if (!remote && (items == null || items.isEmpty())) return;
        String folder = remote ? networkDefault(path) : items.get(0).folder;
        String slot = "albumName:" + path;
        var input = new EditText(this);
        input.setSingleLine();
        input.setHint(folder);
        input.setText(title(path));
        input.selectAll();
        prompt(tr(R.string.ui_rename_album), input, tr(R.string.ui_save), () -> {
            String name = input.getText().toString().trim();
            if (remote && networkNameTaken(name.isEmpty() ? folder : name, path)) {
                input.setError(tr(R.string.ui_network_album_name_already_exists));
                return false;
            }
            if (!name.equals(folder) && (name.contains("/") || name.contains("\\"))) {
                input.setError(tr(R.string.ui_names_cannot_contain_path_separators));
                return false;
            }
            boolean backed = !remote && Backup.albums(prefs).contains(path);
            String nextName = name.isEmpty() ? folder : name;
            if (backed && (BackupAlbums.taken(prefs, path, nextName)
                    || VaultBackup.FOLDER.equalsIgnoreCase(nextName))) {
                input.setError(tr(R.string.ui_album_name_already_exists));
                return false;
            }
            var edit = prefs.edit();
            // 拆分旧版同名相册时，原服务器目录仍由另一册使用，不能直接改名。
            boolean separate = backed && BackupAlbums.conflicts(prefs).contains(path);
            if (separate) {
                edit.putLong("backupDisabledAt:" + Backup.source(prefs, path), System.currentTimeMillis())
                        .putString("backupSource:" + path, java.util.UUID.randomUUID().toString())
                        .remove(Backup.STATUS + path);
            }
            if (name.isEmpty() || name.equals(folder)) edit.remove(slot);
            else edit.putString(slot, name);
            edit.apply();
            if (separate) BackupJob.configure(this);
            else if (!remote) BackupJob.relocate(this, path, null);
            render();
            return true;
        }, null);
    }

    // 加锁后立即重建收藏索引，列表和封面都不能继续引用私密照片。
    void refreshProtectedAlbums() {
        var favorites = new ArrayList<Media>();
        for (Media m : all)
            if (m.favorite && !m.trash && !security.locked(m.path)) favorites.add(m);
        albums.put("收藏", favorites);
        recent.clear();
        if (album != null && security.locked(album)) leaveProtectedAlbum();
        render();
    }

    private void leaveProtectedAlbum() {
        if (vault.open()) vault.leave();
        if (viewer != null) viewer.close();
        selection.clear();
        if (album != null && album.startsWith("net:")) {
            net.close();
            albums.remove(album);
        }
        album = null;
    }

    void openAlbum(String key) {
        if (key.equals("更多")) {
            inMore = true;
            render();
            return;
        }
        security.access(key, () -> {
            if (VaultStore.TITLE.equals(key)) vault.enter();
            else if (key.startsWith("net:")) net.open(key);
            else {
                album = key;
                render();
            }
        });
    }

    void options(String key) {
        if (!key.equals(album) && Backup.albums(prefs).contains(key)) {
            String current = album;
            BackupRestore.read(this, key, records -> {
                if (Objects.equals(current, album) && !settingsVisible && !selection.active)
                    options(key, records.get(Backup.source(prefs, key)));
            });
        } else options(key, null);
    }

    private void options(String key, BackupRestore.Summary released) {
        boolean remote = key.startsWith("net:");
        View subfolders = remote ? new ScanRange(this, key).row : null;
        String lock = security.locked(key) ? tr(R.string.ui_unlock_album) : tr(R.string.ui_lock_album);
        String toggle = hidden(key) ? tr(R.string.ui_show_on_home_screen) : tr(R.string.ui_hide_from_home_screen);
        // 只有相册内的更多菜单提供内容排序，首页长按只管理相册。
        boolean inside = key.equals(album);
        record Entry(String name, int icon) {}
        var entries = new ArrayList<Entry>();
        if (inside) entries.add(new Entry(tr(R.string.ui_sort), R.drawable.ic_drag));
        int visibility = !remote || !inside ? entries.size() : -1;
        if (visibility >= 0) entries.add(new Entry(toggle, hidden(key) ? R.drawable.ic_show : R.drawable.ic_hide));
        int editNetwork = remote ? entries.size() : -1;
        if (remote && inside) entries.add(new Entry(NetworkLogin.usesKey(this, key) ? tr(R.string.ui_replace_private_key) : tr(R.string.ui_change_password),
                R.drawable.ic_key));
        else if (remote) entries.add(new Entry(tr(R.string.ui_edit_connection), R.drawable.ic_settings));
        int lockIndex = entries.size();
        entries.add(new Entry(lock, security.locked(key) ? R.drawable.ic_unlock : R.drawable.ic_lock));
        int rename = entries.size();
        entries.add(new Entry(tr(R.string.ui_rename), R.drawable.ic_edit));
        boolean localOptions = !remote && !inside && key.contains("/");
        boolean backed = localOptions && Backup.albums(prefs).contains(key);
        int sync = backed ? entries.size() : -1;
        if (backed) entries.add(new Entry(tr(R.string.ui_sync_now), R.drawable.ic_sync));
        boolean stop = generating.active(key);
        int generate = remote && !inside ? entries.size() : -1;
        if (generate >= 0) entries.add(stop ? new Entry(tr(R.string.ui_stop_generating_thumbnails), R.drawable.ic_stop)
                : new Entry(tr(R.string.ui_generate_thumbnails), R.drawable.ic_grid));
        int shareCode = remote ? entries.size() : -1;
        if (remote) entries.add(new Entry(tr(R.string.qr_share), R.drawable.ic_qr));
        int clearThumbnails = entries.size();
        if (remote && !inside) entries.add(new Entry(tr(R.string.ui_clear_thumbnail_cache), R.drawable.ic_trash));
        int removeNetwork = remote ? entries.size() : -1;
        if (remote) entries.add(new Entry(tr(R.string.ui_remove_network_album), R.drawable.ic_remove));
        int free = backed ? entries.size() : -1;
        if (backed) entries.add(new Entry(tr(R.string.ui_free_up_space), R.drawable.ic_remove));
        int backup = localOptions ? entries.size() : -1;
        if (localOptions) entries.add(new Entry(backed ? tr(R.string.ui_turn_off_backup)
                : tr(R.string.ui_enable_backup), R.drawable.ic_backup_busy));
        int restore = free >= 0 && released != null ? entries.size() : -1;
        if (restore >= 0) entries.add(new Entry(tr(BackupRestore.LABEL), R.drawable.ic_restore));
        int resetCover = entries.size();
        if (!inside && AlbumCovers.hasLocalCover(this, key))
            entries.add(new Entry(tr(R.string.ui_restore_cover), R.drawable.ic_restore));
        choose(
                title(key),
                entries.stream().map(Entry::name).toArray(String[]::new),
                i -> menuDrawable(entries.get(i).icon()),
                subfolders, remote && !inside ? 1 : 0, removeNetwork,
                index -> {
                    if (index == shareCode) {
                        albumQr.share(key);
                        return;
                    }
                    if (remote && !inside && index == clearThumbnails) {
                        security.prompt(key, () -> generating.confirmClear(key, null));
                        return;
                    }
                    if (index == visibility) {
                        // 本机和网络相册共用隐藏设置，移出最后一个相册时返回相册页。
                        prefs.edit().putBoolean("hide:" + key, !hidden(key)).apply();
                        album = null;
                        if (inMore && grid != null && grid.getAdapter() instanceof Tiles tiles
                                && tiles.hiddenOnly && tiles.getItemCount() == 1) inMore = false;
                        render();
                        return;
                    }
                    if (index == sync) {
                        Backup.syncAlbum(this, key);
                        return;
                    }
                    if (index == backup) {
                        if (prefs.contains(Backup.TARGET)) Backup.toggle(this, key);
                        else BackupCard.choose(this, () -> Backup.toggle(this, key));
                        return;
                    }
                    if (index == free) {
                        if (release == null) new BackupRelease(this, key).start();
                        return;
                    }
                    if (index == restore) {
                        BackupRestore.confirm(this, key, released);
                        return;
                    }
                    if (index == resetCover) {
                        AlbumCovers.resetLocal(this, key);
                        return;
                    }
                    if (index == generate) {
                        if (stop) generating.stop(key);
                        else generating.start(key);
                        return;
                    }
                    if (inside && index == 0) {
                        SortMenu.show(this, key);
                        return;
                    }
                    if (index == lockIndex) {
                        security.toggle(key);
                        return;
                    }
                    if (index == rename) {
                        security.prompt(key, () -> renameAlbum(key));
                        return;
                    }
                    if (index == editNetwork) {
                        security.prompt(key, () -> {
                            if (inside) net.editLogin(key);
                            else net.editConfig(key);
                        });
                        return;
                    }
                    if (index != removeNetwork) return;
                    generating.stop(key);
                    var scope = net.cacheScope(key);
                    if (floatingViewer != null && scope.equals(floatingViewer.m.scope)) {
                        floatingViewer.m.removed = true;
                        if (floatingViewer.videoServer != null) floatingViewer.videoServer.releaseBuffers();
                    }
                    security.forget(key);
                    if (key.equals(prefs.getString(Backup.TARGET, null))) Backup.target(this, null);
                    AlbumDrag.forgetNetwork(this, key);
                    discardNetworkCache(scope);
                    if (key.equals(album)) {
                        net.close();
                        albums.remove(key);
                    }
                    album = null;
                    render();
                });
    }

    // 移除相册或更换数据源时，只清理旧配置对应的缓存。
    void discardNetworkCache(String scope) {
        io.execute(() -> {
            DownloadCache.remove(this, scope, null);
            NetworkCover.removeAlbum(this, scope);
            DirectoryIndex.remove(this, scope);
            FolderPreview.clear(this, scope);
        });
        thumbnails.schedule(io, scope, List.of(), true);
    }

    // 系统确认移入回收站后立即清理，即使之后只授予部分媒体权限也不留下旧预览。
    void discardLocal(List<Media> items) {
        if (items.isEmpty()) return;
        for (var item : items) item.removed = true;
        recent.clear();
        io.execute(() -> {
            var ids = new HashSet<String>();
            for (var item : items) ids.add(item.thumbnailId());
            thumbnails.removeItems("local", ids);
        });
    }

    private boolean refreshing, deferredReload;

    // net.active 只标记相册配置表单与目录选择弹层。
    private boolean browsingNetwork() {
        return vault.open() || net.active || (album != null && album.startsWith("net:"));
    }

    void resumeLibrary() {
        search.resumePending();
        if (net != null && net.scanning()) root.post(net::resumeScan);
        if (deferredReload
                && viewer == null
                && !selection.active
                && !browsingNetwork()
                && !settingsVisible) reload();
        else updates.resume();
    }

    boolean refreshLibrary(PullRefresh pull) {
        if (selection.active || viewer != null || settingsVisible || net.active) return false;
        if (vault.open()) return false;
        // 网络目录不依赖本机照片权限。
        if (album != null && album.startsWith("net:")) return net.refreshAlbum(pull);
        if (refreshing) return false;
        if (!allowed()) {
            manageMedia();
            return false;
        }
        if (album == null || !album.contains("/")) {
            reload(true);
            return true;
        }
        refreshing = true;
        int token = ++epoch;
        AlbumScan.request(this, album, photos, () -> {
            if (token != epoch || isDestroyed()) return;
            refreshing = false;
            if (pull.detached() || viewer != null || selection.active || browsingNetwork()) {
                pull.finish(false);
                deferredReload = true;
                resumeLibrary();
            } else reload(true);
        });
        return true;
    }

    private View addHeader(LinearLayout body, boolean home) {
        String heading = album != null ? title(album) : inMore ? tr(R.string.ui_more) : tab ? tr(R.string.ui_albums_tab) : "S Picture";
        if (net.folders.inside()) heading = AlbumFolders.name(net.folders.path());
        LinearLayout top = scrollableHeader(heading, home ? null : this::onBackPressed, this::scrollCurrentToTop);
        body.addView(top, -1, dp(PAGE_HEADER));
        if (inMore && album == null) {
            top.addView(orderIcon = SortMenu.button(this), dp(48), dp(48));
            search.action(body, top);
            return null;
        }
        if (!tab) {
            if (width() < 360) {
                ((TextView) top.getChildAt(0))
                        .setAutoSizeTextTypeUniformWithConfiguration(
                                17, 29, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            }
            if (flow) search.homeAction(body, top);
            return ViewModes.attach(this, top);
        } else if (home) {
            top.addView(orderIcon = SortMenu.button(this), dp(48), dp(48));
            search.action(body, top);
            top.addView(button(R.drawable.ic_add, tr(R.string.ui_add_network_album), () -> net.form()), dp(48), dp(48));
        } else {
            if (album.startsWith("net:")) net.display.attach(top);
            top.addView(orderIcon = SortMenu.button(this), dp(48), dp(48));
            search.action(body, top);
            if ("已删除".equals(album) && !albums.getOrDefault(album, List.of()).isEmpty())
                top.addView(
                        button(
                                R.drawable.ic_more,
                                tr(R.string.ui_more),
                                () ->
                                        choose(
                                                tr(R.string.ui_recently_deleted),
                                                new String[] {deletion.clearLabel()},
                                                menuIcons(R.drawable.ic_trash), null, 0, 0,
                                                i -> deletion.clear())),
                        dp(48),
                        dp(48));
            else if (!net.folders.inside() && (album.contains("/") || album.startsWith("net:")))
                top.addView(button(R.drawable.ic_more, tr(R.string.ui_more), () -> options(album)), dp(48), dp(48));
        }
        return null;
    }

    private final DragSelection dragSelection = new DragSelection(this);

    // 从窗口层接续长按拖选，避免与列表滚动、下拉刷新争抢触摸。
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        // 入场时立即接管触摸，退出时防止点穿到底层相册。
        if (viewer != null && event.getActionMasked() == MotionEvent.ACTION_DOWN
                && viewer.transition.handleDown()) return true;
        return dragSelection.handle(event) || super.dispatchTouchEvent(event);
    }

    void beginSelection(int index) {
        if (fullscreen != null) fullscreen.reset();
        search.dismiss();
        Media item = photos.get(index);
        boolean select = !selection.contains(item);
        boolean entering = !selection.active;
        selection.toggle(item);
        if (entering) {
            grid.stopScroll();
            navigationSurface();
            selectionBar = new SelectionBar(this, listBody, listNavigation, true);
            ((Tiles) grid.getAdapter()).selectionChanged();
        } else {
            selectionBar.update();
            ((Tiles) grid.getAdapter()).refreshMarks(grid);
        }
        dragSelection.start(index, select);
    }

    void finishSelection() {
        dragSelection.stop();
        selection.clear();
        search.dismiss();
        if (vault.open()) vault.refreshPending();
        if (selectionBar == null || !selectionBar.restore()) {
            render();
            return;
        }
        selectionBar = null;
        navigationSurface();
        ((Tiles) grid.getAdapter()).selectionChanged();
        resumeLibrary();
    }

    private void detachAlbumGrid() {
        if (grid == null || renderedAlbum == null || grid.getAdapter() == null) return;
        // 瀑布流保存的分列数组仍由旧布局管理器持有。先分离它，避免清空适配器时连同记录一起清空。
        grid.setLayoutManager(null);
        grid.setAdapter(null);
    }

    // 目录切换沿用同一相册标识，不能把上一层滚动位置套用到下一层。
    void renderFolder(Parcelable position) {
        if (grid != null && grid.getAdapter() instanceof Tiles old) old.suspendVisible();
        detachAlbumGrid();
        albumPosition = position;
        render();
    }

    List<Media> visibleMedia() {
        var items = album == null ? new ArrayList<Media>(tab ? 0 : all.size())
                : new ArrayList<>(albums.getOrDefault(album, List.of()));
        if (album != null) {
            AlbumOrder.sortMedia(this, items);
        }
        if (!tab) {
            // 同一相册只取一次隐藏设置，避免为每张照片拼接偏好键。
            Set<String> excluded = new HashSet<>(security.lockedAlbums());
            for (String key : albums.keySet())
                if (hidden(key)) excluded.add(key);
            for (Media m : all)
                if (!m.trash && !excluded.contains(m.path)) items.add(m);
        }
        return items;
    }

    // 只对当前本机瀑布流应用增量结果。空状态和布局模式切换仍走完整渲染。
    private boolean refreshWaterfall() {
        if (grid == null || settingsVisible || browsingNetwork() || photos.isEmpty()
                || grid.isComputingLayout() || grid.isLayoutSuppressed()
                || !(grid.getAdapter() instanceof Tiles tiles) || !tiles.water
                || tiles.windowWidth != width() || !Objects.equals(renderedAlbum, album)) return false;
        var next = visibleMedia();
        if (search.filtering()) return search.refreshed(next);
        return !next.isEmpty() && tiles.updateWaterfall(next);
    }

    void render() {
        if (fullscreen != null) {
            fullscreen.reset();
            fullscreen = null;
        }
        resetBackMotion();
        dragSelection.stop();
        View previousBody = listBody;
        boolean wasMore = grid != null && grid.getAdapter() instanceof Tiles oldTiles && oldTiles.hiddenOnly;
        // 子目录共用相册标识，路径变化也属于切页。列表刷新仍然保留当前动画进度。
        String folder = album != null && album.startsWith("net:") ? net.folders.path() : null;
        boolean folderChanged = !Objects.equals(renderedFolder, folder);
        boolean pageChanged = previousBody != null && (!Objects.equals(renderedAlbum, album)
                || folderChanged || wasMore != (album == null && inMore));
        boolean returning = album == null && (renderedAlbum != null || wasMore && !inMore)
                || folderChanged && renderedFolder != null && (folder == null || renderedFolder.startsWith(folder));
        search.page(settingsVisible);
        renderedFolder = folder;
        boolean switching = !tab && !settingsVisible && currentPhotoLayout >= 0
                && currentPhotoLayout != (flow ? 3 : level) && anchor < 0;
        PhotoAnchor switchAnchor = null;
        int secure = WindowManager.LayoutParams.FLAG_SECURE;
        getWindow().setFlags(security.locked(album) ? secure : 0, secure);
        // 离开网络相册后，丢弃仍在连接或读取目录的请求。
        if (net != null
                && net.server != null
                && !net.active
                && (settingsVisible || !tab || album == null || !album.startsWith("net:")))
            net.close();
        if (album != null
                && album.equals(renderedAlbum)
                && grid != null
                && grid.getChildCount() > 0)
            albumPosition = grid.getLayoutManager().onSaveInstanceState();
        else if (!Objects.equals(renderedAlbum, album)) albumPosition = null;
        TileTransition change = !settingsVisible && Objects.equals(renderedAlbum, album)
                ? TileTransition.capture(this) : null;
        // 离开相册时释放所有网格订阅，包括仍在执行的本机 Glide 请求。
        if (grid != null && grid.getAdapter() instanceof Tiles old) old.suspendVisible();
        detachAlbumGrid();
        net.previews.listVisible(started && !settingsVisible && viewer == null);
        if (!Objects.equals(renderedAlbum, album)) {
            albumEpoch++;
            if (security.locked(renderedAlbum)) {
                recent.clear();
                com.bumptech.glide.Glide.get(this).clearMemory();
            }
        }
        renderedAlbum = album;
        if (grid != null && grid.getAdapter() instanceof Tiles old && old.albums) {
            (old.hiddenOnly ? moreAnchor : albumAnchor).remember(grid);
            coverRatios.flush();
        }
        if (currentPhotoLayout >= 0 && grid != null) {
            PhotoAnchor position = PhotoAnchor.capture(grid, photos);
            if (position != null) photoPositions.put(currentPhotoLayout, position);
            if (switching) switchAnchor = position;
        }
        currentPhotoLayout = settingsVisible || tab ? -1 : flow ? 3 : level;
        background(BG);
        navigationSurface();
        orderIcon = null;
        if (settingsPage != null) settingsPage.detach(!settingsVisible);
        boolean home = !inMore && album == null;
        int nextTab = home && !selection.active ? activeTab() : -1;
        int direction = renderedTab < 0 || nextTab < 0 ? 0 : nextTab - renderedTab;
        int sign = Integer.signum(direction) * (root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -1 : 1);
        boolean blending = transitionTab(previousBody, sign);
        root.removeAllViews();
        // 多选中切换屏幕尺寸时也保留首页原有布局，退出多选无需再重建网格。
        boolean keepHome = home && !tab;
        FrostedShell glass = settingsVisible || !selection.active || keepHome ? new FrostedShell(this) : null;
        LinearLayout shell = glass != null ? glass : box(true);
        LinearLayout body = home ? new TabBody(this, activeTab()) : box(true);
        root.addView(shell);

        listBody = body;
        hiddenSearchNav = null;
        listNavigation = home && glass != null ? glass.floatNavigation(nav(renderedTab)) : null;
        renderedTab = nextTab;
        if (listNavigation == null) {
            navigationRail = null;
            Arrays.fill(navItems, null);
        }
        flex(shell, body);
        if (blending) {
            body.setTranslationX(sign * PageMotion.distance(this) * 2);
            body.setAlpha(.82f);
            PageMotion.settle(body, PageMotion.duration(this));
        } else PageMotion.slide(this, body, direction, false, false);
        if (settingsVisible) {
            grid = null;
            if (settingsPage == null) settingsPage = new SettingsPage(this);
            settingsPage.attach(body);
            return;
        }
        grid = glass != null ? glass.createGrid() : new RecyclerView(this);
        View dates = !selection.active || keepHome ? addHeader(body, home) : null;
        photos = visibleMedia();
        if (search.filtering() && (!tab || album != null))
            photos.removeIf(item -> !search.matches(item.name));
        pad(grid, GUTTER - Tiles.TILE_INSET, 0);
        if (listNavigation != null) {
            grid.setClipToPadding(false);
            grid.setPadding(grid.getPaddingLeft(), 0, grid.getPaddingRight(), dp(FrostedShell.CLEARANCE));
        }
        View content = grid;
        if ((!selection.active || keepHome) && !vault.open() && (!home || tab || !photos.isEmpty() || search.filtering())) {
            var pull = new PullRefresh(this, grid);
            if (dates != null) pull.follow(dates);
            else if (search.homeField()) pull.follow(search.createHomeField());
            content = pull;
        } else if (glass != null && vault.open()) {
            var viewport = new FrameLayout(this);
            viewport.addView(grid);
            content = viewport;
        }
        if (content == grid && dates != null) {
            // 空媒体库没有滚动容器，仍可在授权前切换日期范围。
            var lp = new LinearLayout.LayoutParams(-1, dp(ViewModes.ROW_HEIGHT));
            lp.leftMargin = lp.rightMargin = dp(GUTTER);
            body.addView(dates, lp);
        }
        if (glass != null && content != grid)
            glass.watch(grid, body, listNavigation);
        flex(body, content);
        selectionBar = selection.active ? new SelectionBar(this, body, listNavigation, keepHome) : null;
        Tiles tiles = new Tiles(this);
        boolean drillDown = anchor >= 0;
        tiles.attach(grid);
        // 相册封面和照片共用瀑布流布局，时间线不参与全屏滚动。
        if (grid.getLayoutManager() instanceof WaterfallLayout && glass != null && content != grid
                && prefs.getBoolean(FullscreenBrowse.KEY, false))
            fullscreen = new FullscreenBrowse(this, glass, listNavigation);
        if (content instanceof FrameLayout) search.attach(tiles);
        if (keyboardVisible) keyboardChanged(true);
        resumeLibrary();
        boolean changing = change != null && change.prepare(grid, tiles, body);
        if (direction == 0 && !changing && !selection.active) {
            if (pageChanged) PageMotion.page(this, body, returning);
            else PageMotion.resume(this, body, previousBody);
        }
        if (switchAnchor != null) switchAnchor.restore(grid, tiles);
        else if (!changing && !tab && !drillDown && photoPositions.containsKey(currentPhotoLayout))
            photoPositions.get(currentPhotoLayout).restore(grid, tiles);
        if (tiles.albums) (tiles.hiddenOnly ? moreAnchor : albumAnchor).restore(grid, tiles);
        if (!changing && album != null && albumPosition != null && !drillDown)
            grid.getLayoutManager().onRestoreInstanceState(albumPosition);
        if (tiles.getItemCount() == 0 && !search.filtering()) {
            if (content instanceof PullRefresh pull) body = pull.emptyPanel();
            else body.removeView(content);
            if (album != null && album.startsWith("net:")) {
                net.attachEmptyAlbum(body, album);
                return;
            }
            if (vault.open()) {
                var empty = label(albums.containsKey(album) ? tr(R.string.ui_no_encrypted_photos_or_videos) : tr(R.string.ui_reading_status), 16, false);
                empty.setGravity(CENTER);
                empty.setTextColor(Screen.MUTED);
                flex(body, empty);
                return;
            }
            if ("收藏".equals(album) && allowed()) {
                LinearLayout panel = box(true);
                panel.setGravity(CENTER);
                pad(panel, 20, 16);
                ImageView star = new ImageView(this);
                icon(star, R.drawable.ic_heart);
                tint(star, BLUE);
                panel.addView(star, dp(36), dp(36));
                var title = label(tr(R.string.ui_no_favorites_yet), 19, true);
                title.setGravity(CENTER);
                pad(title, 0, 10);
                panel.addView(title, -1, -2);
                var hint = label(tr(R.string.ui_open_a_photo_or_video_and), 14, false);
                hint.setGravity(CENTER);
                hint.setTextColor(AppTheme.color(0xff526476, 0xffafc0d3));
                panel.addView(hint, -1, -2);
                var browse = label(tr(R.string.ui_browse), 15, true);
                browse.setGravity(CENTER);
                browse.setTextColor(ON_ACCENT);
                browse.setBackground(shape(BLUE, 16));
                taps.bind(browse, v -> navigate(false));
                browse.setMinWidth(dp(128));
                browse.setMinHeight(dp(48));
                pad(browse, 16, 8);
                var params = new LinearLayout.LayoutParams(-2, -2);
                params.topMargin = dp(24);
                panel.addView(browse, params);
                // 窄屏允许说明换行，横屏或大字号时仍能滚动到按钮。
                ScrollView scroll = new ScrollView(this);
                scroll.setFillViewport(true);
                scroll.addView(panel, -1, -2);
                flex(body, scroll);
                return;
            }
            TextView empty =
                    label(
                            !allowed() ? tr(R.string.ui_allow_photo_and_video_access) : tiles.hiddenOnly ? tr(R.string.ui_no_hidden_albums)
                                    : "已删除".equals(album) ? tr(R.string.ui_trash_is_empty) : tr(R.string.ui_no_photos_or_videos),
                            16,
                            false);
            empty.setGravity(CENTER);
            taps.bind(
                    empty,
                    v -> {
                        if (allowed()) reload();
                        else manageMedia();
                    });
            flex(body, empty);
        }
    }

    void open(int index) {
        if (fullscreen != null) fullscreen.reset();
        search.dismiss();
        viewer = new Viewer(this, index);
        updatePreviewVisibility();
        viewer.show();
        viewer.transition.enter();
    }
}
