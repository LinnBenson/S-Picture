package io.todu.spicture;

import android.content.*;
import android.net.Uri;
import android.provider.MediaStore;

import java.time.*;
import java.util.*;

final class Media {
    final String name, folder, path, mime;
    final long time, size;
    // 没有拍摄时间时列表用修改时间排序，还原时不能把它写成拍摄时间。
    boolean hasCaptureTime;
    final int width, height;
    volatile int sourceEdge;
    // 仅在当前文件版本经系统原图解码后复用普通预览。
    boolean checkedSdr;
    final boolean trash;
    boolean favorite;
    final LocalDate day;
    volatile Uri uri;
    VaultStore.Entry vault;
    String remote, remoteTag;
    // 仅随当前媒体对象保留，不把传输校验值写入相册配置。
    volatile byte[] transferredDigest, sftpHeader;
    volatile String autoCoverAlbum;
    // 记录最近一次缩略图加载结果，是否重试由队列按文件版本判断。
    boolean previewFailed;
    volatile boolean removed;
    // 媒体列表比网格卡片存活更久，不通过回调持有已离屏的视图。
    volatile java.lang.ref.WeakReference<java.util.function.Consumer<android.graphics.Bitmap>> firstFrame;
    // 网络目录没有原图尺寸，复用缩略图比例，不改变缓存标识。
    float previewRatio = 1;
    // 只有索引或解码结果能确认比例，首次显示的正方形占位不算。
    boolean ratioKnown;
    String scope = "local";
    long modified, fileModified;
    private volatile String identity, version;

    // 网络和加密图片可能缺少尺寸，只读取本地文件头，避免把预览像素当作原图尺寸。
    void readSourceEdge(ContentResolver resolver, Uri source) {
        try (var input = resolver.openInputStream(source)) {
            var options = new android.graphics.BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeStream(input, null, options);
            if (source.equals(uri) && options.outWidth > 0 && options.outHeight > 0)
                sourceEdge = Math.max(options.outWidth, options.outHeight);
        } catch (java.io.IOException | RuntimeException ignored) {
            // 文件已移走或格式不支持时仍允许自由缩放。
        }
    }

    String thumbnailId() {
        if (identity == null)
            identity = scope + "." + ThumbnailStore.hash(remote != null ? remote : uri.toString());
        return identity;
    }

    String contentKey() {
        if (version == null)
            version =
                    thumbnailId()
                            + "."
                            + ThumbnailStore.hash(
                                    modified + ":" + time + ":" + size + ":" + width + ":" + height
                                            + ":" + mime + ":" + name + ":" + trash
                                            + (remoteTag == null ? "" : ":" + remoteTag)
                                            + (video() ? ":frame2" : ""));
        return version;
    }

    // 三星 SEF 视频不一定延伸至文件尾，单独保存视频起点。
    volatile long samsungOffset = -1;
    volatile long motion;
    // 独立配对的视频没有内嵌偏移，不能把它的长度交给安卓实况裁切流程。
    volatile Media pairedVideo;
    volatile String liveId;

    boolean live() {
        return motion > 0 || pairedVideo != null && !pairedVideo.removed;
    }

    volatile long duration;

    static String clock(long ms) {
        long seconds = ms / 1000;
        return seconds >= 3600
                ? String.format(
                        Locale.ROOT,
                        "%d:%02d:%02d",
                        seconds / 3600,
                        seconds / 60 % 60,
                        seconds % 60)
                : String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    Media(
            Uri uri,
            String name,
            String path,
            String mime,
            long time,
            long size,
            int width,
            int height,
            boolean favorite,
            boolean trash) {
        this.uri = uri;
        this.name = name;
        this.path = path;
        String[] parts = path.split("/");
        folder = parts.length == 0 ? "照片" : parts[parts.length - 1];
        this.mime = mime;
        this.time = time;
        this.size = size;
        this.width = width;
        this.height = height;
        sourceEdge = Math.max(width, height);
        this.favorite = favorite;
        this.trash = trash;
        day = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate();
    }

    // 临时公开的照片可参与相册浏览，但预览沿用加密原件的缓存限制。
    boolean privatePreview() {
        return vault != null || temporaryCopy(path, name);
    }

    private static boolean temporaryCopy(String path, String name) {
        return VaultReadCopy.PATH.equals(path) && name.startsWith(VaultReadCopy.PREFIX);
    }

    boolean video() {
        return mime.startsWith("video/");
    }

    // 一次查询合并照片和视频，已删除项目只在回收站展示。
    static android.os.Bundle queryArgs(Long since) {
        var args = new android.os.Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "(media_type IN (1,3) OR (media_type = 0 AND ("
                + "_display_name LIKE '%.jxl' OR _display_name LIKE '%.cr3' OR _display_name LIKE '%.psd'"
                + " OR _display_name LIKE '%.tif' OR _display_name LIKE '%.tiff' OR _display_name LIKE '%.apng'"
                + " OR _display_name LIKE '%.avifs' OR _display_name LIKE '%.wmv' OR _display_name LIKE '%.asf'"
                + " OR _display_name LIKE '%.rmvb' OR _display_name LIKE '%.rm')))"
                + (since == null ? "" : " AND generation_modified > " + since));
        return args;
    }

    // 下载集合和系统扫描器返回的地址可能不同，备份索引统一使用媒体库的实际分类。
    static Uri collection(String volume, int type) {
        return switch (type) {
            case MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.getContentUri(volume);
            case MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.getContentUri(volume);
            default -> MediaStore.Files.getContentUri(volume);
        };
    }

    static List<Media> read(ContentResolver resolver, String volumeName, Long since) {
        return read(resolver, volumeName, since, null);
    }

    // 备份只查已选目录，沿用相册的格式识别和媒体地址规则。
    static List<Media> read(ContentResolver resolver, String volumeName, Long since, String album) {
        return read(resolver, volumeName, since, album, null);
    }

    static List<Media> read(ContentResolver resolver, String volumeName, Long since, String album,
            BackupRun cancelled) {
        List<Media> result = new ArrayList<>();
        String[] fields = {
            "_id",
            "_display_name",
            "relative_path",
            "mime_type",
            "datetaken",
            "date_modified",
            "_size",
            "width",
            "height",
            "is_favorite",
            "is_trashed",
            "orientation",
            "volume_name",
            "duration",
            "generation_modified", "media_type"
        };
        var args = queryArgs(since);
        if (album != null) {
            String selection = args.getString(ContentResolver.QUERY_ARG_SQL_SELECTION);
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection + " AND relative_path = ?");
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{album});
        }
        try (var c =
                resolver.query(MediaStore.Files.getContentUri(volumeName), fields, args, cancelled == null ? null : cancelled.query)) {
            if (c == null) throw new IllegalStateException("媒体库查询失败");
            while (c.moveToNext()) {
                if (cancelled != null && cancelled.getAsBoolean()) throw new android.os.OperationCanceledException();
                if (c.isNull(1)) continue;
                String name = c.getString(1);
                // 整库扫描正常展示临时照片，按相册读取的备份和释放空间任务跳过副本。
                if (album != null && temporaryCopy(c.getString(2), name)) continue;
                String mime = MediaFormats.resolve(name, c.getString(3));
                if (mime == null) continue;
                String volume = c.getString(12);
                // 文件扩展名和媒体库分类可能不一致，操作地址必须使用系统实际登记的集合。
                Uri base = collection(volume, c.getInt(15));
                boolean rotate = c.getInt(11) % 180 != 0;
                long taken = c.getLong(4);
                Media item =
                        new Media(
                                ContentUris.withAppendedId(base, c.getLong(0)),
                                name,
                                Objects.toString(c.getString(2), "照片"),
                                mime,
                                taken > 0 ? taken : c.getLong(5) * 1000,
                                c.getLong(6),
                                c.getInt(rotate ? 8 : 7),
                                c.getInt(rotate ? 7 : 8),
                                c.getInt(9) != 0,
                                c.getInt(10) != 0);
                item.hasCaptureTime = taken > 0;
                item.duration = c.getLong(13);
                item.modified = c.getLong(14);
                if (album != null) item.fileModified = c.getLong(5);
                result.add(item);
            }
        }
        // 增量记录由 LibrarySnapshot 合并后统一稳定排序，保留同一时间的原始顺序。
        if (since == null && album == null) result.sort(Comparator.comparingLong((Media m) -> m.time).reversed());
        return result;
    }
}
