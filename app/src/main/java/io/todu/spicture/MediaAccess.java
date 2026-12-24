package io.todu.spicture;

/** 根据系统实际授权区分整库、单一类型和用户选定的部分媒体。 */
enum MediaAccess {
    FULL(R.string.ui_full_photo_and_video_access),
    IMAGES(R.string.ui_photo_access_only),
    VIDEOS(R.string.ui_video_access_only),
    IMAGES_SELECTED(R.string.ui_all_photos_and_selected_videos),
    VIDEOS_SELECTED(R.string.ui_all_videos_and_selected_photos),
    SELECTED(R.string.ui_selected_photos_and_videos_only),
    NONE(R.string.ui_access_denied);

    final int label;

    MediaAccess(int label) {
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
