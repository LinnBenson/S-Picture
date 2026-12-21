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
        if (item.remote != null || item.vault != null) return item.time;
        try (var file = resolver.openFileDescriptor(item.uri, "r")) {
            if (file != null) {
                long time = fileTime(file);
                if (time > 0) return time;
            }
        } catch (Exception unavailable) {
            // 有些提供方只返回管道，再查询媒体库的秒级时间。
        }
        String column = MediaStore.MediaColumns.DATE_MODIFIED;
        try (var rows = resolver.query(item.uri, new String[]{column}, null, null, null)) {
            if (rows != null && rows.moveToFirst()) return rows.getLong(0) * 1000L;
        } catch (RuntimeException ignored) {
            // 原修改时间未知时，不用拍摄时间替代。
        }
        return 0;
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

    // 网络目录条目只提供修改时间，另存到本机时优先使用原片 EXIF 中的拍摄时间。
    static long taken(ExifInterface source, long fallback) {
        if (source == null) return fallback;
        String date = source.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
        if (date == null) return fallback;
        try {
            var local = LocalDateTime.parse(date.trim(), DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss",
                    Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT));
            String offset = source.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL);
            ZoneId zone = offset == null ? ZoneId.systemDefault() : ZoneOffset.of(offset.trim());
            String fraction = source.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL);
            int ms = fraction != null && fraction.matches("[0-9]+")
                    ? Integer.parseInt((fraction + "000").substring(0, 3)) : 0;
            return local.atZone(zone).toInstant().toEpochMilli() + ms;
        } catch (DateTimeException invalid) {
            return fallback;
        }
    }
}
