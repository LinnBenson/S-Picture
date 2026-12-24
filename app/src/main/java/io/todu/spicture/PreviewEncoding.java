package io.todu.spicture;

import android.graphics.Bitmap;

import java.io.OutputStream;
import java.util.regex.Pattern;

/** 网络列表和封面共用一次编码，原图与大图显示缓存不经过这里。 */
final class PreviewEncoding {
    // 仅匹配文件名和直接父目录，不扫描像素或读取额外的远端元数据。
    private static final Pattern TEXT_IMAGE = Pattern.compile(
            "スクリーンショット|画面キャプチャ|スキャン|書類|QRコード|스크린샷|화면 캡처|스캔|문서|截图|截圖|截屏|屏幕快照|螢幕快照|屏幕捕获|文字|文档|文檔|扫描件|掃描件|二维码|二維碼"
                    + "|screen[ _-]?(?:shot|capture|grab)|snipping[ _-]?tool"
                    + "|(?:^|[/_. -])(?:text|documents?|scans?|scanned|qr[ _-]?code)(?=$|[^a-z])",
            Pattern.CASE_INSENSITIVE);

    static boolean write(Bitmap bitmap, String path, boolean video, boolean cover, OutputStream output) {
        if (!video && (bitmap.hasAlpha() || textImage(path))) {
            // 无损模式的参数控制编码工作量，较低的值可减少批量生成时的耗时。
            return bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 20, output);
        }
        return bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, cover ? 95 : 92, output);
    }

    private static boolean textImage(String path) {
        int separator = path.lastIndexOf('/');
        int start = path.lastIndexOf('/', separator - 1) + 1;
        return TEXT_IMAGE.matcher(path).region(start, path.length()).find();
    }
}
