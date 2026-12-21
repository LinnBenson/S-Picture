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
        // 系统可能把 PSD 归到图片中。没有可用解码器时，不生成列表项或网络封面。
        if (name.regionMatches(true, name.length() - 4, ".psd", 0, 4)
                || "image/vnd.adobe.photoshop".equalsIgnoreCase(reported)
                || "image/x-photoshop".equalsIgnoreCase(reported)
                || "image/psd".equalsIgnoreCase(reported)
                || "image/x-psd".equalsIgnoreCase(reported)) {
            return android.graphics.ImageDecoder.isMimeTypeSupported("image/vnd.adobe.photoshop")
                    ? "image/vnd.adobe.photoshop" : null;
        }
        if (media(reported)) return reported;
        int dot = name.lastIndexOf('.');
        if (dot < 0) return null;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (media(type)) return type;
        return switch (ext) {
            case "jpg", "jpeg", "jpe", "jfif", "jfi", "pjpeg", "mpo" -> "image/jpeg";
            case "apng", "png" -> "image/png";
            case "webp" -> "image/webp";
            case "heif", "hif", "heifs" -> "image/heif";
            case "heic", "heics" -> "image/heic";
            case "avif", "avifs" -> "image/avif";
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
            case "tif", "tiff" -> "image/tiff";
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

    private static boolean media(String type) {
        return type != null && (type.startsWith("image/") || type.startsWith("video/"));
    }
}
