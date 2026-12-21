package io.todu.spicture;

import android.webkit.MimeTypeMap;

import java.util.Locale;

/** 保留媒体库已识别的类型，补齐不同系统版本缺失或误判的扩展名。 */
final class MediaFormats {
    static boolean mpeg(String name, String type) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mpg") || lower.endsWith(".mpeg") || "video/mpeg".equals(type);
    }

    static String resolve(String name, String reported) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return media(reported) ? reported : null;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        // 系统可能把相机文件归入 HEIF，或仅返回通用二进制类型。
        String extra = switch (ext) {
            case "psd" -> "image/vnd.adobe.photoshop";
            case "avifs" -> "image/avif";
            case "apng" -> "image/apng";
            case "cr3" -> "image/x-canon-cr3";
            case "tif", "tiff" -> "image/tiff";
            case "jxl" -> "image/jxl";
            case "wmv" -> "video/x-ms-wmv";
            case "asf" -> "video/x-ms-asf";
            case "rmvb", "rm" -> "video/vnd.rn-realvideo";
            default -> null;
        };
        if (extra != null) return extra;
        if (media(reported)) return reported;
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (media(type)) return type;
        return switch (ext) {
            case "jpg", "jpeg", "jpe", "jfif", "jfi", "pjpeg", "mpo" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "heif", "hif", "heifs" -> "image/heif";
            case "heic", "heics" -> "image/heic";
            case "avif" -> "image/avif";
            case "svg" -> "image/svg+xml";
            case "ico" -> "image/x-icon";
            case "dib", "bmp" -> "image/bmp";
            case "dng" -> "image/x-adobe-dng";
            case "cr2" -> "image/x-canon-cr2";
            case "nef", "nrw" -> "image/x-nikon-" + ext;
            case "arw" -> "image/x-sony-arw";
            case "orf" -> "image/x-olympus-orf";
            case "rw2" -> "image/x-panasonic-rw2";
            case "raf" -> "image/x-fuji-raf";
            case "pef" -> "image/x-pentax-pef";
            case "mov", "qt" -> "video/quicktime";
            case "mkv", "mk3d" -> "video/x-matroska";
            case "webm" -> "video/webm";
            case "mp4", "m4v", "f4v", "m4p" -> "video/mp4";
            case "mts", "m2ts", "ts", "m2t" -> "video/mp2t";
            case "mpeg", "mpg", "vob", "m2p", "mpe" -> "video/mpeg";
            case "3gp", "3gpp" -> "video/3gpp";
            case "3g2", "3gpp2" -> "video/3gpp2";
            case "flv" -> "video/x-flv";
            case "avi" -> "video/x-msvideo";
            case "ogv" -> "video/ogg";
            default -> {
                String guess = java.net.URLConnection.guessContentTypeFromName(name);
                yield media(guess) ? guess : null;
            }
        };
    }

    static boolean specialImage(String mime) {
        return switch (mime) {
            case "image/vnd.adobe.photoshop", "image/jxl", "image/x-canon-cr3", "image/tiff" -> true;
            default -> false;
        };
    }

    static boolean previewOnly(Media item) {
        return specialImage(item.mime) || "image/apng".equals(item.mime)
                || item.name.toLowerCase(Locale.ROOT).endsWith(".avifs");
    }

    private static boolean media(String type) {
        return type != null && (type.startsWith("image/") || type.startsWith("video/"));
    }
}
