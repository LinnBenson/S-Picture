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

import com.bumptech.glide.Glide;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

final class Tiles extends RecyclerView.Adapter<Tiles.Holder> {
    record Item(
            String text,
            String key,
            int index,
            int span,
            float heightRatio,
            int rowSize,
            String summary) {
        Item(String text, String key, int index) {
            this(text, key, index, 1, 0, 0, null);
        }
    }

    // 相邻卡片各留一半间距，列表外侧由页面补齐。
    static final int TILE_INSET = 3;
    private static final int TILE_RADIUS = 10;
    private static final int FOLDER = 3;
    final List<Item> rows;
    final Gallery g;
    final boolean albums, water, timeline;
    final int level, columns, windowWidth, windowHeight;
    private final int contentWidth;

    final boolean hiddenOnly;
    private Paint transparency;
    private final RectF coverBounds = new RectF();
    private int hiddenCount;
    // 功能卡固定在可排序区之后，拖动和持久化共用这一边界。
    int movableCount;

    List<Item> movableRows() {
        return rows.subList(0, movableCount);
    }

    private ScrollRail rail;
    private ItemTouchHelper drag;
    private AlbumDrag manualOrder;

    private final Paint tileBorder = new Paint(Paint.ANTI_ALIAS_FLAG);

    Tiles(Gallery g) {
        this.g = g;
        tileBorder.setStyle(Paint.Style.STROKE);
        tileBorder.setColor(AppTheme.color(0x1f000000, 0x20ffffff));
        tileBorder.setStrokeWidth(Math.max(1f, g.getResources().getDisplayMetrics().density * .5f));
        // 配置回调到达时资源已经更新，旧网格的尺寸要在创建时记录。
        windowWidth = g.width();
        windowHeight = g.getResources().getConfiguration().screenHeightDp;
        albums = g.tab && g.album == null;
        hiddenOnly = albums && g.inMore;
        water = g.tab ? g.album != null : g.flow;
        timeline = !g.tab && !g.flow;
        contentWidth = WaterfallTile.contentWidth(windowWidth, g.wide() && g.album == null && !hiddenOnly);
        if (albums || water) {
            boolean foldableLandscape = windowWidth >= windowHeight && windowHeight >= 600
                    && g.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_SENSOR_HINGE_ANGLE);
            columns = WaterfallTile.columns(contentWidth, foldableLandscape);
        } else {
            columns = g.wide() ? Math.max(4, (windowWidth - 72) / 135) : 3;
        }
        level = g.level;
        boolean remoteAlbum = g.album != null && g.album.startsWith("net:");
        if (water && !remoteAlbum) {
            rows = new MediaRows(g.photos.size());
            return;
        }
        rows = new ArrayList<>();
        if (albums) {
            if (!hiddenOnly && !g.albums.getOrDefault("收藏", List.of()).isEmpty()) add("收藏");
            var ordered = AlbumOrder.keys(g, hiddenOnly);
            for (String key : ordered.keys()) add(key);
            if (!hiddenOnly) {
                movableCount = rows.size();
                hiddenCount = ordered.hiddenCount();
                if (g.security.enabled()) add(VaultStore.TITLE);
                if (hiddenCount > 0) add("更多");
                add("已删除");
                if (AlbumOrder.current(g, null) == AlbumOrder.MANUAL) {
                    AlbumDrag.restore(this);
                    manualOrder = new AlbumDrag(this);
                    drag = new ItemTouchHelper(manualOrder);
                }
            }
            return;
        }
        // 瀑布流和相册按媒体顺序连续排布，只有时间线需要日期标题。
        if (water) {
            // 目录独立于媒体下标，详情翻页和全选只访问当前层的照片与视频。
            if (!g.net.display.foldersLast) addFolders();
            for (int i = 0; i < g.photos.size(); i++) rows.add(new Item(null, null, i));
            if (g.net.display.foldersLast) addFolders();
            return;
        }
        Timeline.layout(
                g.photos,
                level,
                Math.min(6, columns),
                new Timeline.Sink() {
                    @Override
                    public void heading(int index, String title, String summary) {
                        rows.add(new Item(title, null, index, Timeline.SPANS, 0, 0, summary));
                    }

                    @Override
                    public void photo(int index, int span, float ratio, int size) {
                        rows.add(new Item(null, null, index, span, ratio, size, null));
                    }
                });
    }

    private void addFolders() {
        for (var child : g.net.folders.children)
            rows.add(new Item(child.name(), child.path(), -1));
    }

    void folderChanged(String path, AlbumFolders.Child next) {
        for (int i = 0; i < rows.size(); i++) {
            if (!path.equals(rows.get(i).key())) continue;
            int target = i;
            if (next != null) {
                // 扫描中追加的目录可能位于媒体之后，改名时只在目录区内移动。
                int position = g.net.folders.children.indexOf(next);
                if (position < 0) return;
                target = position + (g.net.display.foldersLast ? g.photos.size() : 0);
                rows.remove(i);
                rows.add(target, new Item(next.name(), next.path(), -1));
                if (rail != null) rail.invalidateIndex();
                if (target != i) notifyItemMoved(i, target);
            }
            notifyItemChanged(target);
            return;
        }
    }

    void appendFolders() {
        int start = rows.size();
        addFolders();
        notifyItemRangeInserted(start, rows.size() - start);
    }

    void appendMedia(int index) {
        int start = rows.size();
        for (int i = index; i < g.photos.size(); i++) rows.add(new Item(null, null, i));
        notifyItemRangeInserted(start, rows.size() - start);
        refreshViewport();
    }

    // 顶部新增时直接展示新照片，正在浏览中间内容时沿用列表维护的可见位置。
    boolean updateWaterfall(List<Media> next) {
        if (!(rows instanceof MediaRows mediaRows) || rows.size() != g.photos.size()) return false;
        // 先按旧列表判断是否停在顶部，插入通知发出后旧首项的下标已经改变。
        boolean followHead = !next.isEmpty() && !g.photos.isEmpty()
                && next.get(0) != g.photos.get(0) && PhotoAnchor.atTop(container);
        if (!WaterfallChanges.apply(this, mediaRows, next)) return false;
        if (rail != null) rail.invalidateIndex();
        if (followHead && container.getLayoutManager() instanceof WaterfallLayout layout)
            layout.scrollToPositionWithOffset(0, 0);
        refreshViewport();
        return true;
    }

    // 其余收藏的内容没变，交给列表调整位置，避免重新解码后续所有缩略图。
    void favoriteRemoved(int index) {
        ((MediaRows) rows).resize(g.photos.size());
        if (rail != null) rail.invalidateIndex();
        notifyItemRemoved(index);
    }

    void add(String key) {
        rows.add(new Item(g.title(key), key, -1));
    }

    // 仅用于恢复同一列表中已展示过的网络封面。
    Map<Uri, Float> restoredCovers = Collections.emptyMap();
    private RecyclerView container;
    private VisibleTiles viewport;

    void cancelDrag() {
        if (manualOrder != null) manualOrder.cancel();
    }

    void attach(RecyclerView grid) {
        container = grid;
        // 全页网格由父容器决定尺寸，批量通知只需更新内部卡片。“更多”仍按内容测量。
        if (water || albums) grid.setHasFixedSize(true);
        DefaultItemAnimator animator = albums || water ? new WaterfallAnimator() : new DefaultItemAnimator();
        animator.setSupportsChangeAnimations(false);
        animator.setRemoveDuration(140);
        animator.setMoveDuration(230);
        animator.setAddDuration(160);
        grid.setItemAnimator(animator);
        if (albums || water) {
            var manager = new WaterfallLayout(columns);
            registerAdapterDataObserver(manager.changes);
            if (g.album != null && g.album.startsWith("net:")) {
                manager.setItemPrefetchEnabled(false);
                grid.setItemViewCacheSize(0);
            }
            grid.setLayoutManager(manager);
        } else {
            var manager = new GridLayoutManager(g, timeline ? Timeline.SPANS : columns);
            manager.setSpanSizeLookup(
                    new GridLayoutManager.SpanSizeLookup() {
                        public int getSpanSize(int i) {
                            return rows.get(i).span;
                        }
                    });
            manager.getSpanSizeLookup().setSpanIndexCacheEnabled(true);
            manager.getSpanSizeLookup().setSpanGroupIndexCacheEnabled(true);
            grid.setLayoutManager(manager);
        }
        viewport = new VisibleTiles(grid, this);
        grid.setAdapter(this);
        if (drag == null) rail = new ScrollRail(grid, this);
        if (drag != null) {
            manualOrder.attach(grid);
            drag.attachToRecyclerView(grid);
        }
        if (rows instanceof MediaRows && g.anchor >= 0) {
            if (!rows.isEmpty()) grid.scrollToPosition(Math.max(0, Math.min(g.anchor, rows.size() - 1) - 1));
            g.anchor = -1;
        } else if (!albums && g.anchor >= 0) {
            for (int i = rows.size() - 1; i >= 0; i--)
                if (rows.get(i).index <= g.anchor) {
                    grid.scrollToPosition(Math.max(0, i - 1));
                    break;
                }
            g.anchor = -1;
        }
    }

    @Override
    public int getItemCount() {
        return rows.size();
    }

    @Override
    public int getItemViewType(int i) {
        if (rows instanceof MediaRows) return 0;
        if (albums) {
            String key = rows.get(i).key;
            return key.equals("更多") || key.equals("已删除") || VaultStore.TITLE.equals(key) ? 2 : 0;
        }
        if (rows.get(i).key != null) return FOLDER;
        return rows.get(i).text != null ? 1 : 0;
    }

    // 整个网格复用一块小纹理，棋盘格只参与显示，不写入缩略图缓存。
    private Paint checkerboard() {
        if (transparency != null) return transparency;
        int cell = Math.max(1, g.dp(7));
        int side = cell * 2;
        Bitmap tile = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        tile.eraseColor(AppTheme.color(0xfff8f9fb, 0xff293543));
        Canvas canvas = new Canvas(tile);
        Paint paint = new Paint();
        paint.setColor(AppTheme.color(0xffccd3dc, 0xff405165));
        canvas.drawRect(0, 0, cell, cell, paint);
        canvas.drawRect(cell, cell, side, side, paint);
        transparency = new Paint();
        transparency.setShader(new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
        return transparency;
    }

    final class ThumbnailView extends ImageView {
        private Path corners;
        private final int radius;
        private String measuredCover;
        private Uri networkCover;
        private WaterfallTile coverTile;
        private Holder folder;
        private CoverShade shade;

        // 网络封面没有媒体索引，直接复用解码结果，避免额外读取文件。
        void bindCover(WaterfallTile outer, Media media, Uri uri) {
            coverTile = outer;
            if (media != null && media.width > 0 && media.height > 0) {
                measuredCover = null;
                outer.bindCoverRatio((float) media.height / media.width);
                return;
            }
            Float saved = networkCover == null ? null : restoredCovers.get(networkCover);
            if (saved != null) {
                measuredCover = null;
                outer.bindCoverRatio(saved);
                return;
            }
            measuredCover = uri == null ? null : CoverRatios.key(uri, media);
            Float ratio = measuredCover == null ? null : g.coverRatios.get(measuredCover, albums);
            outer.bindCoverRatio(ratio == null ? WaterfallTile.ICON_RATIO : ratio);
        }

        @Override
        public void setImageDrawable(Drawable drawable) {
            boolean hadPreview = getDrawable() != null;
            super.setImageDrawable(drawable);
            if (folder != null && hadPreview != (drawable != null))
                folder.folderBadge(drawable != null);
            if (folder == null && !albums) return;
            if (shade != null) shade.bind(drawable);
            if (drawable == null) {
                setScaleType(ScaleType.FIT_CENTER);
                return;
            }
            if (drawable instanceof TransitionDrawable layers && layers.getNumberOfLayers() > 0)
                drawable = layers.getDrawable(layers.getNumberOfLayers() - 1);
            int width = drawable.getIntrinsicWidth(), height = drawable.getIntrinsicHeight();
            if (width <= 0 || height <= 0) return;
            float ratio = (float) height / width;
            // 仅在显示时裁切长封面，缓存仍保留原始比例。
            setScaleType(ratio > WaterfallTile.MAX_PHOTO_RATIO ? ScaleType.CENTER_CROP : ScaleType.FIT_CENTER);
            if (measuredCover == null) return;
            // 相同封面的不同解码档位可能相差一两个像素，避免反复触发布局。
            Float previous = g.coverRatios.get(measuredCover, albums);
            if (previous != null && Math.abs(previous - ratio) <= previous * .005f) return;
            g.coverRatios.remember(measuredCover, ratio, albums);
            if (coverTile.deferRatio(Math.min(ratio, WaterfallTile.MAX_PHOTO_RATIO))) viewport.ratioReady();
        }

        ThumbnailView(Gallery gallery) {
            super(gallery);
            radius = gallery.dp(TILE_RADIUS);
        }

        @Override
        public void onDrawForeground(Canvas canvas) {
            super.onDrawForeground(canvas);
            // 描边贴着圆角内侧，外层的选中框和焦点框仍可正常覆盖。
            float inset = tileBorder.getStrokeWidth() * .5f;
            canvas.drawRoundRect(inset, inset, getWidth() - inset, getHeight() - inset,
                    radius - inset, radius - inset, tileBorder);
        }

        private void drawThumbnail(Canvas canvas) {
            Drawable image = getDrawable();
            // Glide 淡入结束后仍可能保留过渡容器，检查最终图层。
            if (image instanceof TransitionDrawable transition && transition.getNumberOfLayers() > 0)
                image = transition.getDrawable(transition.getNumberOfLayers() - 1);
            if (image instanceof BitmapDrawable bitmap && bitmap.getBitmap().hasAlpha()) {
                if (albums && getScaleType() == ScaleType.FIT_CENTER) {
                    // 封面等比居中时，棋盘格只衬在图片下方，不铺到卡片留白处。
                    coverBounds.set(getDrawable().getBounds());
                    getImageMatrix().mapRect(coverBounds);
                    coverBounds.offset(getPaddingLeft(), getPaddingTop());
                    canvas.drawRect(coverBounds, checkerboard());
                } else {
                    canvas.drawRect(0, 0, getWidth(), getHeight(), checkerboard());
                }
            }
            super.onDraw(canvas);
        }

        // 按实际显示尺寸记录，避免网络相册首次生成封面后挤动相邻卡片。
        void rememberCover(Map<Uri, Float> ratios) {
            if (networkCover != null && getWidth() > 0 && getHeight() > 0)
                ratios.put(networkCover, (float) getHeight() / getWidth());
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            super.onSizeChanged(w, h, oldW, oldH);
            corners = null;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (canvas.isHardwareAccelerated()) {
                drawThumbnail(canvas);
                return;
            }
            if (corners == null) {
                corners = new Path();
                corners.addRoundRect(
                        0, 0, getWidth(), getHeight(), radius, radius, Path.Direction.CW);
            }
            int state = canvas.save();
            canvas.clipPath(corners);
            drawThumbnail(canvas);
            canvas.restoreToCount(state);
        }
    }

    class Holder extends RecyclerView.ViewHolder {
        FrameLayout tile;
        ThumbnailView image;
        ImageView badge, check;
        AlbumProgress progress;
        BackupCaption backup;
        TextView count;
        TextView caption, state, duration, videoName;
        LinearLayout placeholder, videoBar;
        ImageView fileIcon;
        boolean started;
        Runnable cover;
        int edge;

        boolean delivered() {
            return started && image.getDrawable() != null
                    && (cover != null || !MediaLoad.pendingFrame(state, image));
        }

        // 下载期间和失败时共用文件名卡片，整个区域均可打开详情。
        private void attachPlaceholder() {
            placeholder = g.box(true);
            placeholder.setGravity(CENTER);
            fileIcon = new ImageView(g);
            g.tint(fileIcon, AppTheme.color(0xff56799c, 0xff9dcdff));
            fileIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            g.pad(fileIcon, 22, 10);
            placeholder.addView(fileIcon, g.dp(72), g.dp(48));

            caption.setTextSize(Screen.CAPTION);
            caption.setTextColor(Screen.MUTED);
            caption.setGravity(CENTER);
            caption.setSingleLine();
            caption.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            caption.setPadding(g.dp(12), g.dp(2), g.dp(12), g.dp(10));
            placeholder.addView(caption, -1, -2);
            tile.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));
        }

        // 仅在首次显示视频时添加底栏，先留出时长宽度，再分配文件名空间。
        private void showVideoName(String name) {
            if (videoName == null) {
                videoBar = g.box(false);
                videoBar.setGravity(CENTER_VERTICAL);
                videoName = g.label("", 11, true);
                videoName.setSingleLine();
                videoName.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                videoName.setTextColor(Color.WHITE);
                videoName.setShadowLayer(g.dp(2), 0, g.dp(1), Color.BLACK);
                videoName.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                videoBar.setBackground(g.shape(0xb0080a0d, 6));
                g.pad(videoName, 5, 2);
                videoBar.addView(videoName, new LinearLayout.LayoutParams(0, -2, 1));
                videoBar.addView(duration);
                var params = new FrameLayout.LayoutParams(-1, -2, BOTTOM);
                params.setMargins(g.dp(5), 0, g.dp(5), g.dp(5));
                tile.addView(videoBar, params);
            }
            int dot = name.lastIndexOf('.');
            videoName.setText(dot > 0 ? name.substring(0, dot) : name);
            videoBar.setVisibility(View.VISIBLE);
        }

        private long displayedSeconds = -1;

        // 预览和元数据可能先后返回。复用文字时仍要恢复被占位卡片隐藏的时长。
        private void showDuration(long millis) {
            long seconds = millis / 1000;
            if (seconds != displayedSeconds) {
                duration.setText(Media.clock(millis));
                displayedSeconds = seconds;
            }
            if (duration.getVisibility() != View.VISIBLE) duration.setVisibility(View.VISIBLE);
        }

        private void resetVideoLabel() {
            if (videoBar != null) videoBar.setVisibility(View.GONE);
            duration.setVisibility(View.GONE);
        }

        private void showFilename(Media media, int width) {
            // 宽幅照片的卡片较矮，让图标与文件名并排。
            boolean compact = width * WaterfallTile.mediaRatio(media) < g.dp(92);
            placeholder.setOrientation(compact ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            // 横向占位时收窄图标留白，让窄列仍能显示文件名和扩展名。
            int iconWidth = g.dp(compact ? 40 : 72);
            if (fileIcon.getLayoutParams().width != iconWidth) {
                fileIcon.getLayoutParams().width = iconWidth;
                g.pad(fileIcon, compact ? 6 : 22, 10);
                caption.setPadding(g.dp(compact ? 2 : 12), g.dp(2), g.dp(12), g.dp(compact ? 2 : 10));
            }
            caption.setText(media.name);
            g.icon(fileIcon, media.video() ? R.drawable.ic_play : R.drawable.ic_photos);
            placeholder.setVisibility(View.VISIBLE);
        }

        // 缓存未命中或解码失败时仍显示文件夹，成功后缩为角标以区别普通照片。
        private void folderBadge(boolean preview) {
            if (preview) {
                var params = new FrameLayout.LayoutParams(g.dp(24), g.dp(24), TOP | START);
                params.setMargins(g.dp(8), g.dp(8), 0, 0);
                badge.setLayoutParams(params);
                badge.setBackground(g.shape(0xa0162432, 12));
                g.pad(badge, 4, 4);
                g.tint(badge, Color.WHITE);
            } else {
                badge.setLayoutParams(centeredSymbol(36));
                badge.setBackground(null);
                g.pad(badge, 1, 1);
                g.tint(badge, Screen.BLUE);
            }
        }

        private void iconColor(int accent) {
            ((GradientDrawable) image.getBackground()).setColor(
                    androidx.core.graphics.ColorUtils.blendARGB(Screen.SURFACE, accent, .22f));
            g.tint(badge, accent);
        }

        Holder(int type) {
            super(albums || water ? new WaterfallTile(g) : new FrameLayout(g));
            FrameLayout outer = (FrameLayout) itemView;
            if (water) outer.setMinimumHeight(g.dp(48));
            // 首次绑定发生在布局管理器测量之前，提前指定对应的布局参数。
            outer.setLayoutParams(
                    albums || water
                            ? new StaggeredGridLayoutManager.LayoutParams(-1, -2)
                            : new GridLayoutManager.LayoutParams(-1, -2));
            g.pad(outer, TILE_INSET, TILE_INSET);
            tile = new FrameLayout(g);
            outer.addView(tile, -1, -1);
            boolean coverCard = albums || type == FOLDER;
            if (type != 1) {

                image = new ThumbnailView(g);
                // 年、月、日共用满格缩略图，居中等比裁切仅作用于网格。
                image.setScaleType(coverCard ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER_CROP);
                image.setBackground(g.shape(Screen.FAINT, TILE_RADIUS));
                image.setClipToOutline(true);
                tile.addView(image, -1, -1);
                badge = new ImageView(g);
                badge.setBackground(g.shape(0x99081221, 12));
                g.tint(badge, Color.WHITE);
                g.pad(badge, 4, 4);
                var lp = new FrameLayout.LayoutParams(g.dp(24), g.dp(24));
                lp.setMargins(g.dp(6), g.dp(6), 0, 0);
                tile.addView(badge, lp);
            }
            caption = g.label("", coverCard ? 14 : Screen.SECTION, true);
            if (type == 1) {
                LinearLayout heading = g.box(false);
                g.pad(heading, 2, 0);
                caption.setTextSize(17);
                caption.setSingleLine();
                caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
                caption.setAccessibilityHeading(true);
                g.flex(heading, caption);
                count = g.label("", 13, false);
                count.setTextColor(Screen.MUTED);
                heading.addView(count);
                tile.addView(heading);
            }
            if (!albums && type == 0) {
                state = g.label("", 12, true);
                state.setGravity(CENTER);
                state.setVisibility(View.GONE);
                if (water && g.album != null && g.album.startsWith("net:")) attachPlaceholder();
                else {
                    state.setMinHeight(g.dp(48));
                    state.setMinWidth(g.dp(60));
                    state.setBackground(g.shape(Screen.ACTIVE, 12));
                    tile.addView(state, new FrameLayout.LayoutParams(-2, -2, CENTER));
                }
                duration = g.label("", 12, true);
                duration.setTextColor(Color.WHITE);
                duration.setSingleLine();
                g.pad(duration, 5, 2);
            }
            if (coverCard) albumCaption(type == 2);
            if (type == FOLDER) {
                g.feedback(tile, TILE_RADIUS, Screen.BLUE);
                g.icon(badge, R.drawable.ic_folder);
                iconColor(Screen.BLUE);
                image.folder = this;
            }
        }

        private void albumCaption(boolean utility) {
            var lines = g.box(true);
            lines.setPadding(g.dp(12), g.dp(8), g.dp(12), g.dp(11));
            caption.setSingleLine();
            caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
            caption.setTextColor(Color.WHITE);
            lines.addView(caption, -1, -2);
            count = g.label("", 11, false);
            count.setSingleLine();
            count.setEllipsize(android.text.TextUtils.TruncateAt.END);
            count.setPadding(0, g.dp(2), 0, 0);
            count.setTextColor(0xffebeff4);
            lines.addView(count, -1, -2);

            if (utility) {
                badge.setLayoutParams(centeredSymbol(36));
                badge.setBackground(null);
                g.pad(badge, 1, 1);
            }
            caption.setShadowLayer(g.dp(2), 0, g.dp(1), 0x99000000);
            count.setShadowLayer(g.dp(2), 0, g.dp(1), 0x88000000);
            image.shade = new CoverShade(g.dp(46) + caption.getLineHeight() + count.getLineHeight());
            image.setForegroundGravity(BOTTOM | FILL_HORIZONTAL);
            image.setForeground(image.shade);
            tile.addView(lines, new FrameLayout.LayoutParams(-1, -2, BOTTOM));
            if (drag == null || utility) return;
            lines.setOnClickListener(v -> tile.performClick());
            lines.setSoundEffectsEnabled(false);
            // 禁用系统的重复反馈，只在拖动助手确认进入排序时振动一次。
            itemView.setHapticFeedbackEnabled(false);
            lines.setHapticFeedbackEnabled(false);
            manualOrder.trackGrip(this, lines);
            lines.setOnLongClickListener(v -> manualOrder.start(this, drag));
            androidx.core.view.ViewCompat.addAccessibilityAction(
                    lines, tr(R.string.ui_move_album), (view, args) -> {
                        manualOrder.moveByMenu(getBindingAdapterPosition());
                        return true;
                    });
        }

        private FrameLayout.LayoutParams centeredSymbol(int size) {
            var params = new FrameLayout.LayoutParams(g.dp(size), g.dp(size), CENTER);
            int subtitle = count.getVisibility() == View.GONE ? 0 : count.getLineHeight();
            params.bottomMargin = (caption.getLineHeight() + subtitle + g.dp(12)) / 2;
            return params;
        }
    }

    @Override
    public Holder onCreateViewHolder(ViewGroup parent, int type) {
        return new Holder(type);
    }

    // 单项增减及全选时仅更新勾选标记，不重新请求缩略图。
    void refreshMarks(RecyclerView grid) {
        for (int i = 0; i < grid.getChildCount(); i++) {
            Holder holder = (Holder) grid.getChildViewHolder(grid.getChildAt(i));
            int pos = holder.getBindingAdapterPosition();
            if (pos >= 0 && getItemViewType(pos) == 0
                    && holder.tile.isSelected() != g.selection.contains(g.photos.get(rows.get(pos).index)))
                mark(holder, pos);
        }
    }

    // 只更新已挂载的卡片，离屏缓存重新挂载时再同步，避免重绑触发图片加载。
    void selectionChanged() {
        if (!g.selection.active && viewport != null) viewport.resumeRatios();
        for (int i = 0; i < container.getChildCount(); i++) {
            var holder = (Holder) container.getChildViewHolder(container.getChildAt(i));
            int pos = holder.getBindingAdapterPosition();
            if (pos >= 0) mark(holder, pos);
        }
    }

    private void mark(Holder h, int pos) {
        int type = getItemViewType(pos);
        if (type == FOLDER) {
            h.tile.setAlpha(g.selection.active ? .5f : 1f);
            h.tile.setEnabled(!g.selection.active);
            return;
        }
        if (type != 0 || albums) return;
        if (!g.selection.active) {
            if (h.check != null) {
                h.check.setVisibility(View.GONE);
                h.tile.setSelected(false);
                h.tile.setForeground(null);
            }
            return;
        }
        if (h.check == null) {
            h.check = new ImageView(g);
            g.tint(h.check, Screen.ON_ACCENT);
            g.pad(h.check, 3, 3);
            var params = new FrameLayout.LayoutParams(g.dp(23), g.dp(23), TOP | END);
            params.setMargins(0, g.dp(6), g.dp(6), 0);
            h.tile.addView(h.check, params);
        }
        h.check.setVisibility(View.VISIBLE);
        Media media = g.photos.get(rows.get(pos).index);
        boolean checked = g.selection.contains(media);
        h.tile.setSelected(checked);
        var bg = g.shape(checked ? Screen.BLUE : 0x66000000, 12);
        bg.setStroke(g.dp(1.5f), Color.WHITE);
        h.check.setBackground(bg);
        h.check.setImageResource(checked ? R.drawable.ic_check : 0);
        var outline = g.shape(Color.TRANSPARENT, TILE_RADIUS);
        outline.setStroke(g.dp(3), Screen.BLUE);
        h.tile.setForeground(checked ? outline : null);
    }

    @Override
    public void onBindViewHolder(Holder h, int pos, List<Object> payloads) {
        if (payloads.contains(Selection.class)) mark(h, pos);
        else onBindViewHolder(h, pos);
    }

    @Override
    public void onBindViewHolder(Holder h, int pos) {
        Item item = rows.get(pos);
        if (getItemViewType(pos) == FOLDER) {
            Glide.with(g).clear(h.image);
            var cached = g.net.folderPreview.find(g, item.key);
            int split = item.text.indexOf('\n');
            h.caption.setText(split < 0 ? item.text : item.text.substring(0, split));
            h.count.setVisibility(split < 0 ? View.GONE : View.VISIBLE);
            h.count.setText(split < 0 ? "" : item.text.substring(split + 1));
            h.folderBadge(false);
            h.itemView.setMinimumHeight(h.caption.getLineHeight()
                    + (split < 0 ? 0 : h.count.getLineHeight()) + g.dp(48));
            var outer = (WaterfallTile) h.itemView;
            // 目录路径不变时封面也可能已替换，尺寸跟随本次命中的缩略图。
            float ratio = cached == null ? WaterfallTile.ICON_RATIO : cached.ratio();
            if (ratio > 0) {
                h.image.measuredCover = null;
                outer.bindCoverRatio(ratio);
            } else {
                // 缺少尺寸的旧缩略图只在首次解码时补齐比例。
                h.image.bindCover(outer, null, Uri.fromFile(cached.file()));
            }
            if (cached != null) {
                // 直接显示已有缩略图，保留原比例，不为目录另行下载图片。
                Glide.with(g).asBitmap().load(cached.file()).disallowHardwareConfig()
                        .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                        .override(com.bumptech.glide.request.target.Target.SIZE_ORIGINAL)
                        .dontTransform().into(h.image);
            }
            h.tile.setContentDescription(tr(R.string.ui_subalbum) + item.text);
            mark(h, pos);
            g.taps.bind(h.tile, v -> g.net.openFolder(item.key));
            g.taps.longClick(h.tile, v -> {
                FolderActions.show(g, item.key);
                return true;
            });
            return;
        }
        boolean header = getItemViewType(pos) == 1;
        int available = container.getLayoutManager().getWidth()
                - container.getPaddingLeft() - container.getPaddingRight();
        // 首帧预绑定时列表可能尚未测量，不能按 1 像素的列宽请求缩略图。
        if (available <= 0) available = g.dp(contentWidth);
        int w = Math.max(1, available / columns);
        var params = h.itemView.getLayoutParams();
        int oldHeight = params.height;
        if (timeline) params.height = header ? g.dp(56) : w;
        if (header || albums) h.caption.setText(item.text);
        if (header) h.count.setText(item.summary);
        if (albums) {
            String key = item.key;
            var list = g.albums.getOrDefault(key, List.of());
            boolean remote = key.startsWith("net:");
            boolean utility = getItemViewType(pos) == 2;
            if (remote && h.progress == null) {
                h.progress = new AlbumProgress(g);
                var ring = new FrameLayout.LayoutParams(g.dp(24), g.dp(24), TOP | START);
                ring.setMarginStart(g.dp(38));
                ring.topMargin = g.dp(8);
                h.tile.addView(h.progress, ring);
            }
            if (h.progress != null) h.progress.bind(remote ? key : null);
            Media selected = remote || utility ? null : AlbumCovers.local(g, key, list);
            Uri cover = remote ? g.net.cover(key) : selected == null ? null : selected.uri;
            // 超宽图保留两行文字的最小高度，图片等比完整显示。
            h.itemView.setMinimumHeight(h.caption.getLineHeight() + h.count.getLineHeight()
                    + g.dp(cover == null ? 56 : 22));
            h.image.networkCover = remote ? cover : null;
            h.image.bindCover((WaterfallTile) h.itemView, selected, cover);
            boolean locked = g.security.locked(key);
            h.started = false;
            h.cover = null;
            if (!utility) {
                Glide.with(g).clear(h.image);
                h.image.setImageDrawable(null);
                h.cover = () -> {
                    if (locked) PrivateCover.load(g, h.image, selected, cover);
                    else if (selected != null)
                        MediaLoad.cover(g, selected, h.image, thumbnailEdge(w));
                    else {
                        h.image.setTag(null);
                        Glide.with(g).asBitmap().load(CacheCipher.cover(cover))
                                .disallowHardwareConfig().override(thumbnailEdge(w)).dontTransform()
                                .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                                .skipMemoryCache(true).into(h.image);
                    }
                };
                viewport.schedule();
            }
            int id =
                    switch (key) {
                        case "收藏" -> R.drawable.ic_heart;
                        case VaultStore.TITLE -> R.drawable.ic_lock;
                        case "更多" -> R.drawable.ic_folder;
                        case "已删除" -> R.drawable.ic_trash;
                        default -> remote ? R.drawable.ic_cloud : -1;
                    };
            if (locked && !utility) id = R.drawable.ic_lock;
            h.badge.setVisibility(id < 0 ? View.GONE : View.VISIBLE);
            if (utility) {
                g.icon(h.badge, id);
                // 按类别重新绑定底色和图标色，避免复用卡片时串色。
                int accent = switch (key) {
                    case "已删除" -> AppTheme.color(0xffac4037, 0xffffa5ac);
                    case VaultStore.TITLE -> AppTheme.color(0xff6744a2, 0xffc8abff);
                    default -> Screen.BLUE;
                };
                h.iconColor(accent);
            } else if (id >= 0) {
                g.icon(h.badge, id);
                boolean blank = cover == null;
                var badgeParams = blank ? h.centeredSymbol(36)
                        : new FrameLayout.LayoutParams(g.dp(24), g.dp(24), TOP | START);
                if (!blank) badgeParams.setMargins(g.dp(8), g.dp(8), 0, 0);
                h.badge.setLayoutParams(badgeParams);
                h.badge.setBackground(blank ? null : g.shape(0xa0162432, 12));
                g.tint(h.badge, blank ? Screen.BLUE : Color.WHITE);
            }
            String summary = VaultStore.TITLE.equals(key) ? tr(R.string.ui_protected) : remote ? tr(R.string.ui_network_album)
                    : key.equals("更多") ? tr(R.string.ui_album_count, hiddenCount) : tr(R.string.ui_item_count, list.size());
            boolean backed = !remote && !utility && Backup.albums(g.prefs).contains(key);
            if (backed && h.backup == null) h.backup = new BackupCaption(g.prefs, h.count);
            if (h.backup != null) h.backup.bind(backed ? key : null, summary);
            else h.count.setText(summary);
            g.taps.bind(h.tile, v -> g.openAlbum(key));
            h.tile.setOnLongClickListener(null);
            if (remote || key.contains("/") || !utility && AlbumCovers.hasLocalCover(g, key))
                g.taps.longClick(
                        h.tile,
                        v -> {
                            g.security.access(key, () -> {
                                // 收藏等特殊相册不提供目录改名、隐藏或加锁操作。
                                if (remote || key.contains("/")) g.options(key);
                                else g.choose(g.title(key), new String[]{tr(R.string.ui_restore_cover)},
                                        g.menuIcons(R.drawable.ic_restore),
                                        ignored -> AlbumCovers.resetLocal(g, key));
                            });
                            return true;
                        });
            return;
        }
        if (header) return;
        int index = item.index;
        g.taps.bind(
                h.tile,
                v -> {
                    int row = h.getBindingAdapterPosition();
                    if (row == RecyclerView.NO_POSITION) return;
                    int current = rows.get(row).index();
                    if (g.selection.active) {
                        g.selection.toggle(g.photos.get(current));
                        g.selectionBar.update();
                        mark(h, row);
                    } else g.open(current);
                });
        Media m = g.photos.get(index);
        h.tile.setContentDescription(m.name);
        g.taps.longClick(
                h.tile,
                v -> {
                    int row = h.getBindingAdapterPosition();
                    if (row == RecyclerView.NO_POSITION) return false;
                    g.beginSelection(rows.get(row).index());
                    return true;
                });
        mark(h, pos);
        if (timeline) {
            float density = g.getResources().getDisplayMetrics().density;
            params.height =
                    g.dp(
                            Timeline.height(
                                    available / density,
                                    g.getResources().getConfiguration().screenHeightDp,
                                    item.heightRatio,
                                    item.rowSize));
        }
        if (water) {
            // 超宽视频给播放标记和底栏分别留出空间，避免时长覆盖图标。
            h.itemView.setMinimumHeight(m.video() ? g.dp(42) + h.duration.getLineHeight() : g.dp(48));
            // 老缓存可能没有比例，先用目录索引占位，图片加载后再补齐。
            if (m.remote != null && !m.ratioKnown) g.thumbnails.restoreRatio(m);
            ((WaterfallTile) h.itemView).bind(m);
        }
        if (oldHeight != params.height) h.itemView.requestLayout();
        MediaLoad.unbind(h.state);
        h.state.setVisibility(View.GONE);
        h.started = false;
        h.image.setTag(m);
        Glide.with(g).clear(h.image);
        h.image.setImageDrawable(null);
        h.resetVideoLabel();
        if (h.placeholder != null) {
            h.showFilename(m, w);
        } else if (m.video()) {
            h.showVideoName(m.name);
            if (m.duration > 0) {
                h.showDuration(m.duration);
            }
        }
        h.badge.setVisibility(View.GONE);
        int requested = timeline ? Math.max(params.height, w * columns * item.span / Timeline.SPANS) : w;
        h.edge = m.remote == null ? thumbnailEdge(requested) : remoteEdge(m, requested, 0);
        viewport.schedule();
    }

    void startPreview(Holder h) {
        if (h.cover != null) {
            h.started = true;
            h.cover.run();
            return;
        }
        Media m = (Media) h.image.getTag();
        var session = g.net.previews.session();
        if (session.getAsBoolean()) return;
        h.started = true;
        Runnable load =
                () -> {
                    if (session.getAsBoolean() || h.image.getTag() != m || g.isDestroyed()) return;
                    if (h.placeholder != null && m.previewFailed && h.image.getDrawable() == null) {
                        h.placeholder.setVisibility(View.VISIBLE);
                        h.resetVideoLabel();
                        h.badge.setVisibility(View.GONE);
                        return;
                    }
                    // 文件头无法识别时，使用已解码的加密缩略图比例，不参与网络封面缓存。
                    boolean missingSize = m.vault != null && (m.width <= 0 || m.height <= 0);
                    if (water && (m.remote != null || missingSize) && h.image.getDrawable() != null) {
                        if (h.placeholder != null) h.placeholder.setVisibility(View.GONE);
                        if (m.remote != null) {
                            if (m.video()) h.showVideoName(m.name);
                            g.net.folderPreview.remember(g, m);
                        }
                        var preview = h.image.getDrawable();
                        if (preview.getIntrinsicWidth() > 0 && preview.getIntrinsicHeight() > 0) {
                            if (!m.ratioKnown) {
                                m.previewRatio = (float) preview.getIntrinsicHeight() / preview.getIntrinsicWidth();
                                m.ratioKnown = true;
                            }
                            var tile = (WaterfallTile) h.itemView;
                            if (tile.deferRatio(WaterfallTile.mediaRatio(m))) viewport.ratioReady();
                        }
                    }
                    if (m.video() && m.duration > 0) {
                        h.showDuration(m.duration);
                    } else if (m.video() && m.uri != null) readDuration(h, m);
                    h.badge.setVisibility(m.video() || m.live() ? View.VISIBLE : View.GONE);
                    if (m.video() || m.live())
                        g.icon(h.badge, m.video() ? R.drawable.ic_play : R.drawable.ic_live);
                };
        if (m.remote != null && h.image.getWidth() > 0 && h.image.getHeight() > 0)
            h.edge = remoteEdge(m, h.image.getWidth(), h.image.getHeight());
        MediaLoad.bind(g, m, h.image, h.state, false, load, h.edge);
        if (Motion.needsDetection(m))
            g.io.execute(
                    () -> {
                        if (!session.getAsBoolean()) Motion.detect(g, m);
                        g.runOnUiThread(
                                () -> {
                                    if (h.image.getTag() == m && m.live()) {
                                        g.icon(h.badge, R.drawable.ic_live);
                                        h.badge.setVisibility(View.VISIBLE);
                                    }
                                });
                    });
    }

    // 已完成的卡片保留画面，只有未交付的任务需要取消并在重新可见时补发。
    void suspend(Holder h) {
        if (!h.started || h.delivered()) return;
        h.started = false;
        if (h.cover != null) {
            h.image.setTag(null);
            if (!g.isDestroyed()) Glide.with(g).clear(h.image);
            return;
        }
        MediaLoad.unbind(h.state);
        if (!g.isDestroyed()) Glide.with(g).clear(h.image);
        h.image.setImageDrawable(null);
        if (h.placeholder != null) {
            h.resetVideoLabel();
            h.placeholder.setVisibility(View.VISIBLE);
        }
    }

    void suspendVisible() {
        if (viewport != null) viewport.suspend();
        for (int i = 0; i < container.getChildCount(); i++) {
            Holder h = (Holder) container.getChildViewHolder(container.getChildAt(i));
            if (h.state != null || h.cover != null) suspend(h);
        }
    }

    void refreshViewport() {
        if (viewport != null) viewport.schedule();
    }

    @Override
    public void onViewAttachedToWindow(Holder h) {
        int pos = h.getBindingAdapterPosition();
        if (!albums && pos >= 0 && (g.selection.active || h.check != null || h.getItemViewType() == FOLDER))
            mark(h, pos);
        if (h.itemView instanceof WaterfallTile tile && tile.hasPendingRatio()) viewport.ratioReady();
        if (h.state != null || h.cover != null) refreshViewport();
    }

    @Override
    public void onViewDetachedFromWindow(Holder h) {
        if (h.state != null || h.cover != null) suspend(h);
    }

    @Override
    public void onDetachedFromRecyclerView(RecyclerView grid) {
        if (rail != null) rail.detach();
        if (viewport != null) viewport.detach();
    }

    // 首次排版常以方形占位，给居中裁切的横图和竖图留足像素。沿用现有缓存档位。
    static int remoteEdge(Media item, int width, int height) {
        float ratio = item.previewRatio;
        if (height <= 0) height = Math.round(width * ratio);
        int longest = Math.max(width, height);
        if (ratio == 1f) longest = Math.max(longest, Math.round(width * 16f / 9f));
        return Math.max(item.video() ? 512 : 256, thumbnailEdge(longest));
    }

    private static int thumbnailEdge(int width) {
        return width <= 192 ? 256 : width <= 420 ? 512 : 1024;
    }

    @Override
    public void onViewRecycled(Holder h) {
        h.itemView.clearAnimation();
        if (h.image == null) return;
        h.started = false;
        h.cover = null;
        if (h.state != null) MediaLoad.unbind(h.state);
        h.image.setTag(null);
        if (!g.isDestroyed()) Glide.with(g).clear(h.image);
    }

    // 远程视频和系统未提取时长的文件仅在首次显示时读取元数据。
    private void readDuration(Holder h, Media media) {
        var session = g.net.previews.session();
        g.io.execute(
                () -> {
                    if (session.getAsBoolean()) return;
                    try (var reader = new android.media.MediaMetadataRetriever()) {
                        reader.setDataSource(g, media.uri);
                        media.duration =
                                Long.parseLong(
                                        reader.extractMetadata(
                                                android.media.MediaMetadataRetriever
                                                        .METADATA_KEY_DURATION));
                        g.runOnUiThread(
                                () -> {
                                    if (h.image.getTag() == media && media.duration > 0) {
                                        h.showDuration(media.duration);
                                    }
                                });
                    } catch (Exception ignored) {
                    }
                });
    }
}
