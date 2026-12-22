package io.todu.spicture;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.ErrnoException;

import androidx.exifinterface.media.ExifInterface;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** 拍摄时间属于照片内容，修改时间属于文件。网络原片的本机缓存时间没有参考意义。 */
final class PhotoTimes {
    static long modified(ContentResolver resolver, Media item) {
        if (item.vault != null) return item.vault.modified();
        if (item.remote != null) return item.time;
        try (var file = resolver.openFileDescriptor(item.uri, "r")) {
            if (file != null) return modified(resolver, item, file);
        } catch (Exception unavailable) {
            // 有些提供方只返回管道，再查询媒体库的秒级时间。
        }
        return indexedTime(resolver, item);
    }

    private static long indexedTime(ContentResolver resolver, Media item) {
        String column = MediaStore.MediaColumns.DATE_MODIFIED;
        try (var rows = resolver.query(item.uri, new String[]{column}, null, null, null)) {
            if (rows != null && rows.moveToFirst()) return rows.getLong(0) * 1000L;
        } catch (RuntimeException ignored) {
            // 原修改时间未知时，不用拍摄时间替代。
        }
        return 0;
    }

    // 导入加密相册时优先复用已经打开的原件，正常文件无需再次访问提供方。
    static long modified(ContentResolver resolver, Media item, ParcelFileDescriptor file) {
        try {
            long time = fileTime(file);
            if (time > 0) return time;
        } catch (ErrnoException ignored) {
            // 非普通文件沿用媒体库的修改时间。
        }
        return indexedTime(resolver, item);
    }

    private static long fileTime(ParcelFileDescriptor file) throws ErrnoException {
        var stat = Os.fstat(file.getFileDescriptor());
        if (!android.system.OsConstants.S_ISREG(stat.st_mode)) return 0;
        return stat.st_mtim.tv_sec * 1000L + stat.st_mtim.tv_nsec / 1000000L;
    }

    // 只接触应用已获写权限的文件描述符，在关闭触发系统扫描前恢复时间。
    static void restore(ParcelFileDescriptor file, long millis) {
        if (millis <= 0) return;
        try {
            Files.setLastModifiedTime(Paths.get("/proc/self/fd/" + file.getFd()), FileTime.fromMillis(millis));
        } catch (Exception ignored) {
            // 部分存储卷只允许修改内容，时间写入失败不影响成品。
        }
    }

    // 某些媒体提供方在发布或关闭文件时会重新打时间戳，只在时间变化时补写一次。
    static void recheck(ContentResolver resolver, Uri uri, long millis) {
        if (millis <= 0) return;
        try (var file = resolver.openFileDescriptor(uri, "r")) {
            if (file == null || fileTime(file) == millis) return;
        } catch (Exception unavailable) {
            return;
        }
        restoreCopy(resolver, uri, millis);
    }

    static void restoreCopy(ContentResolver resolver, Uri uri, long millis) {
        if (millis <= 0) return;
        try (var file = resolver.openFileDescriptor(uri, "rw")) {
            if (file != null) restore(file, millis);
        } catch (Exception ignored) {
            // 不支持重开时由系统维护文件时间。
        }
    }

    // 缺少拍摄时间时使用数字化时间，日期、时区和小数秒必须取自同一组。
    static long taken(ExifInterface source, long fallback) {
        if (source == null) return fallback;
        boolean original = source.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null;
        String date = source.getAttribute(original ? ExifInterface.TAG_DATETIME_ORIGINAL
                : ExifInterface.TAG_DATETIME_DIGITIZED);
        if (date == null) return fallback;
        String offset = source.getAttribute(original ? ExifInterface.TAG_OFFSET_TIME_ORIGINAL
                : ExifInterface.TAG_OFFSET_TIME_DIGITIZED);
        String fraction = source.getAttribute(original ? ExifInterface.TAG_SUBSEC_TIME_ORIGINAL
                : ExifInterface.TAG_SUBSEC_TIME_DIGITIZED);
        return parseTime(date, offset, fraction, fallback);
    }

    static long parseTime(String date, String offset, String fraction, long fallback) {
        try {
            String text = date.trim();
            String pattern = text.length() > 4 && text.charAt(4) == '-'
                    ? "uuuu-MM-dd HH:mm:ss" : "uuuu:MM:dd HH:mm:ss";
            var local = LocalDateTime.parse(text, DateTimeFormatter.ofPattern(pattern, Locale.ROOT)
                    .withResolverStyle(java.time.format.ResolverStyle.STRICT));
            ZoneId zone = offset == null || offset.trim().isEmpty()
                    ? ZoneId.systemDefault() : ZoneOffset.of(offset.trim());
            String digits = fraction == null ? "" : fraction.trim();
            int ms = digits.matches("[0-9]+") ? Integer.parseInt((digits + "000").substring(0, 3)) : 0;
            return local.atZone(zone).toInstant().toEpochMilli() + ms;
        } catch (DateTimeException invalid) {
            return fallback;
        }
    }
}
