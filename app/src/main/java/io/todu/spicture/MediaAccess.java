package io.todu.spicture;

/** 根据系统实际授权区分整库、单一类型和用户选定的部分媒体。 */
enum MediaAccess {
    FULL("已允许访问全部照片和视频"),
    IMAGES("已允许访问全部照片，未允许视频"),
    VIDEOS("已允许访问全部视频，未允许照片"),
    IMAGES_SELECTED("已允许访问全部照片和部分视频"),
    VIDEOS_SELECTED("已允许访问全部视频和部分照片"),
    SELECTED("仅可访问选定的照片和视频"),
    NONE("未允许访问");

    final String label;

    MediaAccess(String label) {
        this.label = label;
    }

    static MediaAccess resolve(
            int sdk, boolean legacy, boolean images, boolean videos, boolean selected) {
        if (sdk < 33) return legacy ? FULL : NONE;
        if (images && videos) return FULL;
        boolean limited = sdk >= 34 && selected;
        if (images) return limited ? IMAGES_SELECTED : IMAGES;
        if (videos) return limited ? VIDEOS_SELECTED : VIDEOS;
        return limited ? SELECTED : NONE;
    }

    boolean limited() {
        return this == SELECTED || this == IMAGES_SELECTED || this == VIDEOS_SELECTED;
    }
}
