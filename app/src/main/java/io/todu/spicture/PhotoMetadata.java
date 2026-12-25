package io.todu.spicture;

import static androidx.exifinterface.media.ExifInterface.*;

import android.content.ContentResolver;
import android.net.Uri;
import android.provider.MediaStore;
import androidx.exifinterface.media.ExifInterface;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** 副本和实况原片使用同一套拍摄时间规则，不复制已经失效的方向、缩略图及视频偏移。 */
final class PhotoMetadata {
    private static final String[] KEEP = {
        TAG_DATETIME_ORIGINAL, TAG_DATETIME_DIGITIZED, TAG_DATETIME,
        TAG_OFFSET_TIME_ORIGINAL, TAG_OFFSET_TIME_DIGITIZED, TAG_OFFSET_TIME,
        TAG_SUBSEC_TIME_ORIGINAL, TAG_SUBSEC_TIME_DIGITIZED, TAG_SUBSEC_TIME,
        TAG_SENSITIVITY_TYPE, TAG_STANDARD_OUTPUT_SENSITIVITY, TAG_RECOMMENDED_EXPOSURE_INDEX,
        TAG_ISO_SPEED, TAG_ISO_SPEED_LATITUDE_YYY, TAG_ISO_SPEED_LATITUDE_ZZZ, TAG_EXPOSURE_INDEX,
        TAG_SOFTWARE, TAG_X_RESOLUTION, TAG_Y_RESOLUTION, TAG_RESOLUTION_UNIT,
        TAG_SHUTTER_SPEED_VALUE, TAG_BRIGHTNESS_VALUE, TAG_MAX_APERTURE_VALUE,
        TAG_LIGHT_SOURCE, TAG_SCENE_CAPTURE_TYPE, TAG_SENSING_METHOD,
        TAG_CONTRAST, TAG_SATURATION, TAG_SHARPNESS, TAG_DIGITAL_ZOOM_RATIO,
        TAG_SUBJECT_DISTANCE, TAG_SUBJECT_DISTANCE_RANGE, TAG_GAIN_CONTROL,
        TAG_FOCAL_PLANE_X_RESOLUTION, TAG_FOCAL_PLANE_Y_RESOLUTION, TAG_FOCAL_PLANE_RESOLUTION_UNIT,
        TAG_MAKE, TAG_MODEL, TAG_FOCAL_LENGTH, TAG_EXPOSURE_TIME,
        TAG_F_NUMBER, TAG_PHOTOGRAPHIC_SENSITIVITY, TAG_APERTURE_VALUE, TAG_FLASH,
        TAG_WHITE_BALANCE, TAG_METERING_MODE, TAG_FOCAL_LENGTH_IN_35MM_FILM,
        TAG_EXPOSURE_BIAS_VALUE, TAG_EXPOSURE_MODE, TAG_EXPOSURE_PROGRAM, TAG_LENS_MAKE,
        TAG_LENS_MODEL, TAG_LENS_SPECIFICATION, TAG_LENS_SERIAL_NUMBER, TAG_BODY_SERIAL_NUMBER,
        TAG_CAMERA_OWNER_NAME, TAG_ARTIST, TAG_COPYRIGHT, TAG_IMAGE_DESCRIPTION, TAG_USER_COMMENT,
        TAG_GPS_LATITUDE, TAG_GPS_LATITUDE_REF, TAG_GPS_LONGITUDE, TAG_GPS_LONGITUDE_REF,
        TAG_GPS_ALTITUDE, TAG_GPS_ALTITUDE_REF, TAG_GPS_TIMESTAMP, TAG_GPS_DATESTAMP,
        TAG_GPS_IMG_DIRECTION, TAG_GPS_IMG_DIRECTION_REF, TAG_GPS_SPEED, TAG_GPS_SPEED_REF,
        TAG_GPS_SATELLITES, TAG_GPS_DEST_LATITUDE, TAG_GPS_DEST_LATITUDE_REF,
        TAG_GPS_DEST_LONGITUDE, TAG_GPS_DEST_LONGITUDE_REF, TAG_GPS_DEST_BEARING,
        TAG_GPS_DEST_BEARING_REF, TAG_GPS_DEST_DISTANCE, TAG_GPS_DEST_DISTANCE_REF,
        TAG_CUSTOM_RENDERED, TAG_SCENE_TYPE, TAG_FILE_SOURCE, TAG_FLASH_ENERGY,
        TAG_GPS_STATUS, TAG_GPS_MEASURE_MODE, TAG_GPS_DOP, TAG_GPS_DIFFERENTIAL,
        TAG_GPS_TRACK, TAG_GPS_TRACK_REF, TAG_GPS_MAP_DATUM, TAG_GPS_H_POSITIONING_ERROR
    };

    static ExifInterface read(ContentResolver resolver, Media item) throws IOException {
        ExifInterface source = null;
        Uri original = item.remote == null ? MediaStore.setRequireOriginal(item.uri) : item.uri;
        try (var input = resolver.openInputStream(original)) {
            if (input != null) source = new ExifInterface(input);
        } catch (IOException unsupported) {
            if (item.mime.equals("image/jpeg")) throw unsupported;
            // 无 EXIF 的图片使用媒体库或网络目录中的原始时间。
        }
        return source;
    }

    static void copy(ContentResolver resolver, ExifInterface source, long taken, Uri uri) throws IOException {
        try (var descriptor = resolver.openFileDescriptor(uri, "rw")) {
            if (descriptor == null) throw new IOException();
            write(source, new ExifInterface(descriptor.getFileDescriptor()), taken);
        }
        // 在副本仍处于待发布状态时核对拍摄时间及定位，避免交付脱敏副本。
        if (source != null) {
            try (var in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException();
                var saved = new ExifInterface(in);
                verify(source, saved, taken);
            }
        }
    }

    // 厂商私有数据可能依赖原文件偏移，无法重建时保留原片。
    static void rebuild(ExifInterface source, ExifInterface target, long time) throws IOException {
        if (source.getAttributeBytes(TAG_MAKER_NOTE) != null || source.getAttributeBytes(TAG_XMP) != null)
            throw new IOException();
        write(source, target, time);
    }

    static void write(ExifInterface source, ExifInterface target, long time) throws IOException {
        if (source != null) {
            for (String key : KEEP) {
                String value = source.getAttribute(key);
                if (value != null) target.setAttribute(key, value);
            }
        }
        if (target.getAttribute(TAG_DATETIME_ORIGINAL) == null) {
            // 只在没有原始拍摄时间时补写，沿用数字化时间中的时区和小数秒精度。
            String digitized = target.getAttribute(TAG_DATETIME_DIGITIZED);
            String offset = target.getAttribute(TAG_OFFSET_TIME_DIGITIZED);
            String fraction = target.getAttribute(TAG_SUBSEC_TIME_DIGITIZED);
            boolean valid = digitized != null
                    && PhotoTimes.parseTime(digitized, offset, fraction, Long.MIN_VALUE) != Long.MIN_VALUE;
            if (valid) {
                target.setAttribute(TAG_DATETIME_ORIGINAL, digitized.trim().replace('-', ':'));
                if (offset != null && !offset.trim().isEmpty() && target.getAttribute(TAG_OFFSET_TIME_ORIGINAL) == null)
                    target.setAttribute(TAG_OFFSET_TIME_ORIGINAL, offset.trim());
                if (fraction != null && fraction.trim().matches("[0-9]+")
                        && target.getAttribute(TAG_SUBSEC_TIME_ORIGINAL) == null)
                    target.setAttribute(TAG_SUBSEC_TIME_ORIGINAL, fraction.trim());
            } else if (time > 0) {
                writeFallbackTime(target, time);
            }
        }
        target.setAttribute(TAG_ORIENTATION, Integer.toString(ORIENTATION_NORMAL));
        int width = target.getAttributeInt(TAG_IMAGE_WIDTH, 0);
        int height = target.getAttributeInt(TAG_IMAGE_LENGTH, 0);
        if (width > 0 && height > 0) {
            target.setAttribute(TAG_PIXEL_X_DIMENSION, Integer.toString(width));
            target.setAttribute(TAG_PIXEL_Y_DIMENSION, Integer.toString(height));
        }
        target.saveAttributes();
    }

    private static void writeFallbackTime(ExifInterface target, long time) {
        var date = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault());
        target.setAttribute(TAG_DATETIME_ORIGINAL,
                DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.ROOT).format(date));
        if (target.getAttribute(TAG_OFFSET_TIME_ORIGINAL) == null)
            target.setAttribute(TAG_OFFSET_TIME_ORIGINAL,
                    DateTimeFormatter.ofPattern("xxx", Locale.ROOT).format(date));
        if (target.getAttribute(TAG_SUBSEC_TIME_ORIGINAL) == null)
            target.setAttribute(TAG_SUBSEC_TIME_ORIGINAL, String.format(Locale.ROOT, "%03d", time % 1000));
    }

    // 仅报告字段名称，不在提示中带出定位或拍摄内容。
    static final class Mismatch extends IOException {
        final String tag;

        Mismatch(String tag) {
            this.tag = tag;
        }
    }

    static void verify(ExifInterface before, ExifInterface after, long time) throws IOException {
        for (String key : KEEP) verifyField(before, after, key);
        if (time > 0 && after.getAttribute(TAG_DATETIME_ORIGINAL) == null) throw new Mismatch(TAG_DATETIME_ORIGINAL);
    }

    private static void verifyField(ExifInterface before, ExifInterface after, String key) throws IOException {
        String value = before.getAttribute(key);
        if (value == null) return;
        String saved = after.getAttribute(key);
        if (value.equals(saved)) return;
        if (saved == null) throw new Mismatch(key);
        boolean equal = switch (key) {
            case TAG_DATETIME, TAG_DATETIME_ORIGINAL, TAG_DATETIME_DIGITIZED ->
                    value.trim().replace('-', ':').equals(saved.trim().replace('-', ':'));
            case TAG_SUBSEC_TIME, TAG_SUBSEC_TIME_ORIGINAL, TAG_SUBSEC_TIME_DIGITIZED ->
                    value.matches("[0-9]+") && saved.matches("[0-9]+")
                            && value.replaceFirst("0+$", "").equals(saved.replaceFirst("0+$", ""));
            default -> sameMeasurement(key, value, saved);
        };
        if (!equal) throw new Mismatch(key);
    }

    // EXIF 写入器可能约分或改用小数表示；仅数值字段允许等值转换。
    private static boolean sameMeasurement(String key, String before, String after) {
        switch (key) {
            case TAG_X_RESOLUTION, TAG_Y_RESOLUTION, TAG_EXPOSURE_INDEX, TAG_GPS_DOP,
                    TAG_SHUTTER_SPEED_VALUE, TAG_BRIGHTNESS_VALUE, TAG_MAX_APERTURE_VALUE,
                    TAG_SUBJECT_DISTANCE, TAG_DIGITAL_ZOOM_RATIO, TAG_FOCAL_PLANE_X_RESOLUTION,
                    TAG_FOCAL_PLANE_Y_RESOLUTION, TAG_FOCAL_LENGTH, TAG_EXPOSURE_TIME, TAG_F_NUMBER, TAG_APERTURE_VALUE,
                    TAG_EXPOSURE_BIAS_VALUE, TAG_LENS_SPECIFICATION, TAG_GPS_LATITUDE,
                    TAG_GPS_LONGITUDE, TAG_GPS_ALTITUDE, TAG_GPS_IMG_DIRECTION,
                    TAG_GPS_DEST_LATITUDE, TAG_GPS_DEST_LONGITUDE, TAG_GPS_DEST_DISTANCE,
                    TAG_GPS_DEST_BEARING, TAG_FLASH_ENERGY, TAG_GPS_SPEED, TAG_GPS_TRACK, TAG_GPS_H_POSITIONING_ERROR -> { }
            default -> { return false; }
        }
        String[] a = before.split(",", -1), b = after.split(",", -1);
        if (a.length != b.length) return false;
        try {
            for (int i = 0; i < a.length; i++) {
                double x = measurement(a[i]), y = measurement(b[i]);
                if (!Double.isFinite(x) || x != y) return false;
            }
            return true;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static double measurement(String value) {
        int split = value.indexOf('/');
        if (split < 0) return Double.parseDouble(value);
        return Double.parseDouble(value.substring(0, split)) / Double.parseDouble(value.substring(split + 1));
    }
}
