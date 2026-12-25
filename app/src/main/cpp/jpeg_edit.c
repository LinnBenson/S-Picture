#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <setjmp.h>
#include <jpeglib.h>
#include <transupp.h>

// 编解码器共用错误出口，损坏的 JPEG 交回上层处理。
typedef struct {
    struct jpeg_error_mgr error;
    jmp_buf jump;
    struct jpeg_decompress_struct src;
    struct jpeg_compress_struct dst;
    jpeg_transform_info edit;
} Job;

static void failed(j_common_ptr codec) {
    longjmp(((Job *)codec->err)->jump, 1);
}

static int transform(Job *job, FILE *input, FILE *output, int turns,
                     int x, int y, int width, int height) {
    static const JXFORM_CODE rotations[] = {JXFORM_NONE, JXFORM_ROT_90, JXFORM_ROT_180, JXFORM_ROT_270};
    if (setjmp(job->jump)) return 0;
    j_decompress_ptr src = &job->src;
    j_compress_ptr dst = &job->dst;
    jpeg_transform_info *edit = &job->edit;
    src->err = dst->err = jpeg_std_error(&job->error);
    job->error.error_exit = failed;
    jpeg_create_decompress(src);
    jpeg_create_compress(dst);
    jpeg_stdio_src(src, input);
    jpeg_stdio_dest(dst, output);
    // 仅在重新整理本次编码的临时图时复制标记，原片的 EXIF 由上层单独校正。
    int repack = turns == 0 && !x && !y && !width && !height;
    if (repack) jcopy_markers_setup(src, JCOPYOPT_ALL);
    jpeg_read_header(src, TRUE);
    if (turns < 0 || turns > 3 || src->jpeg_color_space != JCS_YCbCr ||
        (long long)src->image_width * src->image_height > 24000000) return 0;
    int w = turns % 2 ? src->image_height : src->image_width;
    int h = turns % 2 ? src->image_width : src->image_height;
    if (repack) {
        width = w;
        height = h;
    }
    int dx = DCTSIZE * (turns % 2 ? src->max_v_samp_factor : src->max_h_samp_factor);
    int dy = DCTSIZE * (turns % 2 ? src->max_h_samp_factor : src->max_v_samp_factor);
    // 不向外扩展裁切框，也不保留可从末尾像块提取的已裁内容。
    if (width <= 0 || height <= 0 || x < 0 || y < 0 || x > w - width || y > h - height ||
        x % dx || y % dy || (width % dx && x + width != w) ||
        (height % dy && y + height != h)) return 0;
    edit->transform = rotations[turns];
    edit->perfect = TRUE;
    edit->crop = TRUE;
    edit->crop_width = width;
    edit->crop_height = height;
    edit->crop_xoffset = x;
    edit->crop_yoffset = y;
    edit->crop_width_set = edit->crop_height_set = JCROP_POS;
    edit->crop_xoffset_set = edit->crop_yoffset_set = JCROP_POS;
    if (!jtransform_request_workspace(src, edit) ||
        edit->output_width != (JDIMENSION)width || edit->output_height != (JDIMENSION)height) return 0;
    jvirt_barray_ptr *blocks = jpeg_read_coefficients(src);
    if (!blocks || src->err->num_warnings) return 0;
    jpeg_copy_critical_parameters(src, dst);
    jvirt_barray_ptr *result = jtransform_adjust_parameters(src, dst, blocks, edit);
    dst->optimize_coding = TRUE;
    jpeg_write_coefficients(dst, result);
    if (repack) jcopy_markers_execute(src, dst, JCOPYOPT_ALL);
    jtransform_execute_transform(src, dst, blocks, edit);
    jpeg_finish_compress(dst);
    return jpeg_finish_decompress(src) && !job->error.num_warnings;
}

JNIEXPORT jboolean JNICALL Java_io_todu_spicture_JpegEdit_write(
        JNIEnv *env, jclass type, jstring from, jstring to, jint turns,
        jint x, jint y, jint width, jint height) {
    const char *source = (*env)->GetStringUTFChars(env, from, NULL);
    if (!source) return JNI_FALSE;
    FILE *input = fopen(source, "rb");
    (*env)->ReleaseStringUTFChars(env, from, source);
    if (!input) return JNI_FALSE;
    const char *target = (*env)->GetStringUTFChars(env, to, NULL);
    FILE *output = target ? fopen(target, "wb") : NULL;
    if (target) (*env)->ReleaseStringUTFChars(env, to, target);
    Job *job = calloc(1, sizeof(Job));
    int ok = job && output && transform(job, input, output, turns, x, y, width, height);
    if (job) {
        jpeg_destroy_compress(&job->dst);
        jpeg_destroy_decompress(&job->src);
        free(job);
    }
    fclose(input);
    if (output && fclose(output)) ok = 0;
    return ok ? JNI_TRUE : JNI_FALSE;
}
