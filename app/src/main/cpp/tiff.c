#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <unistd.h>
#include <tiffio.h>

// 单次只保留一条带或一个瓦片。由 libtiff 展开调色板、色彩空间及透明度。
static int sample(TIFF *t, uint32_t *pixels, uint32_t stride, uint32_t width,
                  uint32_t height, uint32_t step, uint16_t orientation) {
    uint32_t tw = width, th = height;
    int tiled = TIFFIsTiled(t);
    if (tiled) {
        if (!TIFFGetField(t, TIFFTAG_TILEWIDTH, &tw) ||
            !TIFFGetField(t, TIFFTAG_TILELENGTH, &th)) return 0;
    } else {
        TIFFGetFieldDefaulted(t, TIFFTAG_ROWSPERSTRIP, &th);
        if (th > height) th = height;
    }
    if (!tw || !th || (uint64_t)tw * th > 24u * 1024 * 1024) return 0;
    uint32_t *block = malloc((size_t)tw * th * sizeof(*block));
    if (!block) return 0;
    int ok = TIFFSetField(t, TIFFTAG_ORIENTATION, ORIENTATION_TOPLEFT);
    uint32_t w = (width + step - 1) / step, h = (height + step - 1) / step;
    for (uint32_t y = 0; ok && y < height; y += th) {
        uint32_t rows = height - y < th ? height - y : th;
        uint32_t firstY = (y + step - 1) / step * step;
        if (firstY >= y + rows) continue;
        for (uint32_t x = 0; x < width; x += tw) {
            uint32_t firstX = (x + step - 1) / step * step;
            if (firstX >= x + tw) continue;
            ok = tiled ? TIFFReadRGBATileExt(t, x, y, block, 1)
                       : TIFFReadRGBAStripExt(t, y, block, 1);
            if (!ok) break;
            for (uint32_t j = firstY; j < y + rows; j += step) {
                // RGBA 输出自下而上，末尾瓦片保留填充，末尾条带不填充。
                uint32_t row = (tiled ? th : rows) - 1 - (j - y);
                for (uint32_t i = firstX; i < width && i < x + tw; i += step) {
                    uint32_t a = i / step, b = j / step;
                    if (orientation == 2 || orientation == 3 || orientation == 7 || orientation == 8)
                        a = w - 1 - a;
                    if (orientation == 3 || orientation == 4 || orientation == 6 || orientation == 7)
                        b = h - 1 - b;
                    pixels[orientation >= 5 ? a * stride + b : b * stride + a] =
                            block[row * tw + (i - x)];
                }
            }
        }
    }
    free(block);
    return ok;
}

// 禁用文件映射，网络代理描述符取消读取时可以正常返回失败。
JNIEXPORT jobject JNICALL Java_io_todu_spicture_PhotoFormats_00024Tiff_decode(
        JNIEnv *env, jclass cls, jint descriptor, jint side) {
    if (side < 1 || side > 4096) return NULL;
    TIFFOpenOptions *options = TIFFOpenOptionsAlloc();
    if (!options) return NULL;
    TIFFOpenOptionsSetMaxSingleMemAlloc(options, 64 << 20);
    TIFFOpenOptionsSetMaxCumulatedMemAlloc(options, 96 << 20);
    int fd = dup(descriptor);
    off_t saved = lseek(fd, 0, SEEK_CUR);
    TIFF *t = lseek(fd, 0, SEEK_SET) < 0 ? NULL : TIFFFdOpenExt(fd, "photo", "rm", options);
    TIFFOpenOptionsFree(options);
    jobject result = NULL;
    uint32_t width, height;
    uint16_t orientation = 1;
    if (!t || !TIFFGetField(t, TIFFTAG_IMAGEWIDTH, &width) ||
        !TIFFGetField(t, TIFFTAG_IMAGELENGTH, &height) || !width || !height ||
        (uint64_t)width * height > 256000000 || width > 1000000 || height > 1000000) goto end;
    TIFFGetFieldDefaulted(t, TIFFTAG_ORIENTATION, &orientation);
    uint32_t step = ((width > height ? width : height) + side - 1) / side;
    int w = (width + step - 1) / step, h = (height + step - 1) / step;
    jmethodID create = (*env)->GetStaticMethodID(env, cls, "create", "(II)Landroid/graphics/Bitmap;");
    if (!create) goto end;
    jobject bitmap = (*env)->CallStaticObjectMethod(env, cls, create,
            orientation >= 5 ? h : w, orientation >= 5 ? w : h);
    if ((*env)->ExceptionCheck(env) || !bitmap) goto end;
    AndroidBitmapInfo info;
    void *pixels;
    if (AndroidBitmap_getInfo(env, bitmap, &info) == 0 &&
        AndroidBitmap_lockPixels(env, bitmap, &pixels) == 0) {
        if (sample(t, pixels, info.stride / 4, width, height, step, orientation)) result = bitmap;
        AndroidBitmap_unlockPixels(env, bitmap);
    }
end:
    if (t) TIFFClose(t);
    else if (fd >= 0) close(fd);
    if (saved >= 0) lseek(descriptor, saved, SEEK_SET);
    return result;
}
