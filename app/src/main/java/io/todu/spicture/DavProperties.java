package io.todu.spicture;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.xmlpull.v1.XmlPullParser;

/** 每组属性的状态可能出现在属性之后，读完一组再决定是否合并。 */
final class DavProperties {
    String href, tag;
    boolean folder, accepted;
    long size = -1, time;

    static long length(String value) {
        if (value == null) return -1;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    static long date(String value) {
        if (value == null) return 0;
        try {
            return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli();
        } catch (java.time.DateTimeException | ArithmeticException invalid) {
            return 0;
        }
    }

    private static boolean success(String status) {
        String[] parts = status.trim().split("\\s+", 3);
        return parts.length >= 2 && parts[1].matches("2[0-9]{2}");
    }

    static boolean dav(XmlPullParser xml) {
        return "DAV:".equals(xml.getNamespace()) || "".equals(xml.getNamespace());
    }

    static DavProperties read(XmlPullParser xml, boolean backup) throws Exception {
        var result = new DavProperties();
        int depth = xml.getDepth();
        boolean failed = false;
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.getEventType() == XmlPullParser.END_TAG && xml.getDepth() == depth) break;
            if (xml.getEventType() != XmlPullParser.START_TAG || !dav(xml)
                    || xml.getDepth() != depth + 1) continue;
            switch (xml.getName()) {
                case "href" -> result.href = xml.nextText().trim();
                case "status" -> failed = !success(xml.nextText());
                case "propstat" -> result.group(xml);
            }
        }
        if (failed || !result.accepted) {
            if (!backup) return null;
            // 保留失败项的路径，不能把无权限或服务异常当成文件消失。
            result.accepted = false;
            result.folder = false;
            result.size = -1;
        }
        return result;
    }

    private void group(XmlPullParser xml) throws Exception {
        int depth = xml.getDepth();
        var values = new DavProperties();
        boolean ok = false;
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.getEventType() == XmlPullParser.END_TAG && xml.getDepth() == depth) break;
            if (xml.getEventType() != XmlPullParser.START_TAG || !dav(xml)) continue;
            int level = xml.getDepth() - depth;
            if (level == 1 && "status".equals(xml.getName())) ok = success(xml.nextText());
            if (level == 3 && "collection".equals(xml.getName())) values.folder = true;
            if (level != 2) continue;
            switch (xml.getName()) {
                case "getetag" -> values.tag = xml.nextText().trim();
                case "getcontentlength" -> values.size = length(xml.nextText());
                case "getlastmodified" -> values.time = date(xml.nextText());
            }
        }
        if (!ok) return;
        accepted = true;
        folder |= values.folder;
        if (values.size >= 0) size = values.size;
        if (values.time > 0) time = values.time;
        if (values.tag != null && !values.tag.isEmpty()) tag = values.tag;
    }
}
