package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static androidx.exifinterface.media.ExifInterface.*;

import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.widget.LinearLayout;
import androidx.exifinterface.media.ExifInterface;

import java.io.FileDescriptor;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;

/** 打开详情才读取原件元数据，本机、下载缓存和加密相册共用同一套展示规则。 */
final class MediaDetails {
    private record Field(int icon, String label, String text) {}

    // 相册调整过的时间、原片时间、文件修改时间分别取值，统一排序后再交给界面。
    private static final class Dates {
        long indexed, original, modified, fallback;
        String offset;

        Dates(Media item) {
            if (item.vault != null) {
                indexed = item.vault.taken();
                modified = item.vault.modified();
                if (indexed == 0 && modified == 0) fallback = item.time;
            } else if (item.hasCaptureTime) indexed = item.time;
            else modified = item.time;
        }

        void read(ExifInterface exif) {
            original = PhotoTimes.taken(exif, 0);
            if (original == 0) return;
            offset = exif.getAttribute(exif.getAttribute(TAG_DATETIME_ORIGINAL) != null
                    ? TAG_OFFSET_TIME_ORIGINAL : TAG_OFFSET_TIME_DIGITIZED);
        }

        // 媒体库和部分服务器只返回整秒，此时不把精度差异当成用户改过日期。
        private boolean same(long a, long b) {
            return a == b || (a > 0 && b > 0 && a / 1000 == b / 1000 && (a % 1000 == 0 || b % 1000 == 0));
        }

        void show(Actions actions, LinearLayout body) {
            boolean adjusted = indexed > 0 && original != 0 && !same(indexed, original);
            if (indexed > 0 && (original == 0 || adjusted))
                actions.detail(body, R.drawable.ic_date, (adjusted ? tr(R.string.ui_album_date) : tr(R.string.ui_captured)) + date(indexed));
            if (original != 0) {
                long time = !adjusted && indexed % 1000 != 0 && original % 1000 == 0 ? indexed : original;
                String stamp = date(time);
                if (offset != null && !offset.isBlank()) {
                    try {
                        stamp = date(time, ZoneOffset.of(offset.trim())) + " " + offset.trim();
                    } catch (java.time.DateTimeException ignored) {
                        // 部分相机写入无效时区，沿用本地时间。
                    }
                }
                actions.detail(body, R.drawable.ic_date, tr(R.string.ui_captured) + stamp);
            }
            if (modified > 0 && !same(modified, indexed) && !same(modified, original))
                actions.detail(body, R.drawable.ic_date, tr(R.string.ui_modified) + date(modified));
            if (fallback > 0 && !same(fallback, original))
                actions.detail(body, R.drawable.ic_date, tr(R.string.ui_album_date) + date(fallback));
        }
    }

    private static String date(long time) {
        return date(time, ZoneId.systemDefault());
    }

    private static String date(long time, ZoneId zone) {
        String pattern = time % 1000 == 0 ? "yyyy.MM.dd HH:mm:ss" : "yyyy.MM.dd HH:mm:ss.SSS";
        return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).format(Instant.ofEpochMilli(time).atZone(zone));
    }

    private record Version(Media item, Uri uri, long modified, long fileModified, String remoteTag) {
        Version(Media item) {
            this(item, item.uri, item.modified, item.fileModified, item.remoteTag);
        }
    }

    private record Result(Dates dates, List<Field> fields) {
        void show(Actions actions, LinearLayout header) {
            header.removeAllViews();
            dates.show(actions, header);
            for (Field field : fields) {
                String value = field.label().isEmpty() ? field.text() : field.label() + "  " + field.text();
                actions.detail(header, field.icon(), value);
            }
        }
    }

    // 仅保留最近一次读取，关闭弹窗后重开可复用结果，不持有已关闭的视图。
    private Version version;
    private CompletableFuture<Result> request;

    void invalidate() {
        version = null;
        request = null;
    }

    void load(Viewer viewer, Actions actions, LinearLayout body) {
        var g = actions.g;
        var item = actions.m;
        var key = new Version(item);
        var header = g.box(true);
        body.addView(header, -1, -2);
        if (key.uri() == null) {
            new Dates(item).show(actions, header);
            return;
        }
        if (!key.equals(version)) {
            version = key;
            request = CompletableFuture.supplyAsync(() -> read(actions, key.uri()), g.io);
        }
        var task = request;
        var cached = task.isCompletedExceptionally() ? null : task.getNow(null);
        if (cached != null) {
            cached.show(actions, header);
            return;
        }
        new Dates(item).show(actions, header);
        var dialog = viewer.info;
        task.whenCompleteAsync((result, error) -> {
            if (error != null || result == null) {
                if (task == request) invalidate();
                return;
            }
            // 弹窗尚未挂载时也可以填充内容，只允许本次打开的弹窗接收结果。
            if (g.isDestroyed() || g.viewer != viewer || viewer.info != dialog
                    || viewer.m != item || !key.equals(new Version(item))
                    || (item.vault != null && !g.vault.open())) return;
            result.show(actions, header);
        }, g.getMainExecutor());
    }

    private static Result read(Actions actions, Uri uri) {
        var item = actions.m;
        var dates = new Dates(item);
        var fields = new ArrayList<Field>();
        try (var file = actions.resolver.openFileDescriptor(uri, "r")) {
            if (file == null) return null;
            if (item.vault == null && item.remote == null && item.hasCaptureTime)
                dates.modified = PhotoTimes.modified(actions.resolver, item, file);
            if (item.video()) video(file.getFileDescriptor(), fields);
            else photo(new ExifInterface(file.getFileDescriptor()), dates, fields);
            return new Result(dates, fields);
        } catch (Exception ignored) {
            // 读取失败时保留相册记录的日期，下次打开重新读取。
            return null;
        }
    }

    private static void photo(ExifInterface exif, Dates dates, List<Field> fields) {
        dates.read(exif);
        String model = exif.getAttribute(TAG_MODEL);
        String make = exif.getAttribute(TAG_MAKE);
        if (make != null && (model == null || !model.toLowerCase(Locale.ROOT).startsWith(make.toLowerCase(Locale.ROOT))))
            model = model == null ? make : make + " " + model;
        add(fields, R.drawable.ic_camera, "", model);
        add(fields, R.drawable.ic_camera, tr(R.string.ui_lens), exif.getAttribute(TAG_LENS_MODEL));
        var params = new StringJoiner("    ");
        double focal = exif.getAttributeDouble(TAG_FOCAL_LENGTH, 0);
        double aperture = exif.getAttributeDouble(TAG_F_NUMBER, 0);
        double exposure = exif.getAttributeDouble(TAG_EXPOSURE_TIME, 0);
        int iso = exif.getAttributeInt(TAG_PHOTOGRAPHIC_SENSITIVITY, 0);
        if (focal > 0) params.add(focal + " mm");
        if (aperture > 0) params.add("ƒ/" + aperture);
        if (exposure > 0) {
            String seconds = exposure <= 0.5 ? "1/" + Math.round(1 / exposure) : Double.toString(exposure);
            params.add(seconds + tr(R.string.ui_seconds_unit));
        }
        if (iso > 0) params.add("ISO " + iso);
        add(fields, R.drawable.ic_exposure, "", params.toString());
        double[] gps = exif.getLatLong();
        if (gps != null) {
            String location = String.format(Locale.ROOT, "%.6f, %.6f", gps[0], gps[1]);
            double altitude = exif.getAltitude(Double.NaN);
            if (Double.isFinite(altitude)) location += String.format(Locale.ROOT, tr(R.string.ui_altitude), altitude);
            fields.add(new Field(R.drawable.ic_location, "", location));
        }
        add(fields, R.drawable.ic_info, tr(R.string.ui_description), exif.getAttribute(TAG_IMAGE_DESCRIPTION));
        add(fields, R.drawable.ic_info, tr(R.string.ui_author), exif.getAttribute(TAG_ARTIST));
        add(fields, R.drawable.ic_info, tr(R.string.ui_copyright), exif.getAttribute(TAG_COPYRIGHT));
        add(fields, R.drawable.ic_info, tr(R.string.ui_software), exif.getAttribute(TAG_SOFTWARE));
        add(fields, R.drawable.ic_info, tr(R.string.ui_notes), exif.getAttribute(TAG_USER_COMMENT));
    }

    private static void video(FileDescriptor file, List<Field> fields) throws java.io.IOException {
        try (var reader = new MediaMetadataRetriever()) {
            reader.setDataSource(file);
            add(fields, R.drawable.ic_date, tr(R.string.ui_original_date), reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
            add(fields, R.drawable.ic_location, "", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION));
            add(fields, R.drawable.ic_info, tr(R.string.ui_title), reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
            add(fields, R.drawable.ic_info, tr(R.string.ui_author), reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR));
            String duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration != null) add(fields, R.drawable.ic_info, tr(R.string.ui_duration), Media.clock(Long.parseLong(duration)));
        }
    }

    private static void add(List<Field> fields, int icon, String label, String value) {
        if (value == null || value.isBlank()) return;
        String text = value.trim();
        for (Field field : fields) {
            if (field.icon() == icon && field.text().equalsIgnoreCase(text)) return;
        }
        fields.add(new Field(icon, label, text));
    }
}
