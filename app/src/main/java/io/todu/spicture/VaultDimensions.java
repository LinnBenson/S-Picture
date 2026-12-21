package io.todu.spicture;

import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.util.Size;

import androidx.exifinterface.media.ExifInterface;

import java.io.FileDescriptor;
import java.io.IOException;

/** 只读取媒体尺寸和方向，瀑布流使用旋转后的显示宽高。 */
final class VaultDimensions {
    private VaultDimensions() {}

    static Size read(FileDescriptor fd, String mime) throws IOException {
        if (mime.startsWith("video/")) return video(fd);
        var options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFileDescriptor(fd, null, options);
        int rotation = 0;
        try {
            rotation = new ExifInterface(fd).getRotationDegrees();
        } catch (IOException | RuntimeException ignored) {
            // 部分动图和静态图片没有可读的 EXIF。
        }
        return oriented(options.outWidth, options.outHeight, rotation);
    }

    private static Size video(FileDescriptor fd) throws IOException {
        try (var reader = new MediaMetadataRetriever()) {
            reader.setDataSource(fd);
            int width = Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int height = Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            String rotation = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            return oriented(width, height, rotation == null ? 0 : Integer.parseInt(rotation));
        }
    }

    private static Size oriented(int width, int height, int degrees) {
        return degrees % 180 == 0 ? new Size(width, height) : new Size(height, width);
    }
}
