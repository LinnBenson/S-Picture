package io.todu.spicture;

import static androidx.exifinterface.media.ExifInterface.*;

import android.media.MediaMetadataRetriever;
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
                actions.detail(body, R.drawable.ic_date, (adjusted ? "相册时间  " : "拍摄时间  ") + date(indexed));
            if (original != 0) {
                long time = !adjusted && indexed % 1000 != 0 && original % 1000 == 0 ? indexed : original;
                String stamp = offset == null || offset.isBlank() ? date(time)
                        : date(time, ZoneOffset.of(offset.trim())) + " " + offset.trim();
                actions.detail(body, R.drawable.ic_date, "拍摄时间  " + stamp);
            }
            if (modified > 0 && !same(modified, indexed) && !same(modified, original))
                actions.detail(body, R.drawable.ic_date, "修改时间  " + date(modified));
            if (fallback > 0 && !same(fallback, original))
                actions.detail(body, R.drawable.ic_date, "相册时间  " + date(fallback));
        }
    }

    private static String date(long time) {
        return date(time, ZoneId.systemDefault());
    }

    private static String date(long time, ZoneId zone) {
        String pattern = time % 1000 == 0 ? "yyyy.MM.dd HH:mm:ss" : "yyyy.MM.dd HH:mm:ss.SSS";
        return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).format(Instant.ofEpochMilli(time).atZone(zone));
    }

    static void load(Actions actions, LinearLayout body) {
        var g = actions.g;
        var item = actions.m;
        var uri = item.uri;
        var dates = new Dates(item);
        var header = g.box(true);
        body.addView(header, -1, -2);
        if (uri == null) {
            dates.show(actions, header);
            return;
        }
        g.io.execute(() -> {
            var fields = new ArrayList<Field>();
            try (var file = actions.resolver.openFileDescriptor(uri, "r")) {
                if (file != null) {
                    // 只读取本机原件的文件时间，网络下载和加密容器的落盘时间无关。
                    if (item.vault == null && item.remote == null && item.hasCaptureTime)
                        dates.modified = PhotoTimes.modified(actions.resolver, item, file);
                    if (item.video()) video(file.getFileDescriptor(), fields);
                    else photo(new ExifInterface(file.getFileDescriptor()), dates, fields);
                }
            } catch (Exception ignored) {
                // 格式不支持时仍展示相册记录的日期。
            }
            g.runOnUiThread(() -> {
                if (g.isDestroyed() || g.viewer == null || g.viewer.m != item
                        || (item.vault != null && !g.vault.open()) || !body.isAttachedToWindow()) return;
                dates.show(actions, header);
                for (Field field : fields) {
                    String value = field.label().isEmpty() ? field.text() : field.label() + "  " + field.text();
                    actions.detail(body, field.icon(), value);
                }
            });
        });
    }

    private static void photo(ExifInterface exif, Dates dates, List<Field> fields) {
        dates.read(exif);
        String model = exif.getAttribute(TAG_MODEL);
        String make = exif.getAttribute(TAG_MAKE);
        if (make != null && (model == null || !model.toLowerCase(Locale.ROOT).startsWith(make.toLowerCase(Locale.ROOT))))
            model = model == null ? make : make + " " + model;
        add(fields, R.drawable.ic_camera, "", model);
        add(fields, R.drawable.ic_camera, "镜头", exif.getAttribute(TAG_LENS_MODEL));
        var params = new StringJoiner("    ");
        double focal = exif.getAttributeDouble(TAG_FOCAL_LENGTH, 0);
        double aperture = exif.getAttributeDouble(TAG_F_NUMBER, 0);
        double exposure = exif.getAttributeDouble(TAG_EXPOSURE_TIME, 0);
        int iso = exif.getAttributeInt(TAG_PHOTOGRAPHIC_SENSITIVITY, 0);
        if (focal > 0) params.add(focal + " mm");
        if (aperture > 0) params.add("ƒ/" + aperture);
        if (exposure > 0) {
            String seconds = exposure <= 0.5 ? "1/" + Math.round(1 / exposure) : Double.toString(exposure);
            params.add(seconds + " 秒");
        }
        if (iso > 0) params.add("ISO " + iso);
        add(fields, R.drawable.ic_exposure, "", params.toString());
        double[] gps = exif.getLatLong();
        if (gps != null) {
            String location = String.format(Locale.ROOT, "%.6f, %.6f", gps[0], gps[1]);
            double altitude = exif.getAltitude(Double.NaN);
            if (Double.isFinite(altitude)) location += String.format(Locale.ROOT, "  海拔 %.1f 米", altitude);
            fields.add(new Field(R.drawable.ic_location, "", location));
        }
        add(fields, R.drawable.ic_info, "描述", exif.getAttribute(TAG_IMAGE_DESCRIPTION));
        add(fields, R.drawable.ic_info, "作者", exif.getAttribute(TAG_ARTIST));
        add(fields, R.drawable.ic_info, "版权", exif.getAttribute(TAG_COPYRIGHT));
        add(fields, R.drawable.ic_info, "软件", exif.getAttribute(TAG_SOFTWARE));
        add(fields, R.drawable.ic_info, "备注", exif.getAttribute(TAG_USER_COMMENT));
    }

    private static void video(FileDescriptor file, List<Field> fields) throws java.io.IOException {
        try (var reader = new MediaMetadataRetriever()) {
            reader.setDataSource(file);
            add(fields, R.drawable.ic_date, "原片时间", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
            add(fields, R.drawable.ic_location, "", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION));
            add(fields, R.drawable.ic_info, "标题", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
            add(fields, R.drawable.ic_info, "作者", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR));
            String duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration != null) add(fields, R.drawable.ic_info, "时长", Media.clock(Long.parseLong(duration)));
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
