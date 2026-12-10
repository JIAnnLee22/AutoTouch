#define _GNU_SOURCE
#include "matcher.h"
#include <android/bitmap.h>
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define USE_NEON 1
#else
#define USE_NEON 0
#endif

static atomic_uint_fast64_t next_seq_id = 1;

static int min_i(int a, int b) { return a < b ? a : b; }
static int max_i(int a, int b) { return a > b ? a : b; }

static Image *allocate_img(int w, int h, int c, int origin_x, int origin_y) {
    if (w <= 0 || h <= 0 || (uint64_t) w * h > MAX_PIXELS) return NULL;
    Image *image = malloc(sizeof(*image) + (size_t) w * h * c);
    if (image) {
        *image = (Image) {
            .w = w, .h = h, .c = c,
            .origin_x = origin_x, .origin_y = origin_y,
            .seq_id = atomic_fetch_add_explicit(&next_seq_id, 1, memory_order_relaxed),
        };
    }
    return image;
}

static jlong fail(JNIEnv *env, const char *message) {
    jclass type = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (type) (*env)->ThrowNew(env, type, message);
    return 0;
}

static void convert_rgba_row(const uint8_t *p, int pixel_stride, int width, bool color,
                             uint8_t *out, int64_t sum[CHANNELS], int64_t sq[CHANNELS]) {
    int x = 0;
#if USE_NEON
    if (pixel_stride == 4) {
        if (!color) {
            const uint16x4_t w_r = vdup_n_u16(4899);
            const uint16x4_t w_g = vdup_n_u16(9617);
            const uint16x4_t w_b = vdup_n_u16(1868);
            const uint32x4_t bias = vdupq_n_u32(8192);
            uint32x4_t v_sum = vdupq_n_u32(0);
            uint32x4_t v_sq = vdupq_n_u32(0);
            for (; x + 16 <= width; x += 16, p += 64, out += 16) {
                uint8x16x4_t rgba = vld4q_u8(p);
                uint16x8_t r_lo = vmovl_u8(vget_low_u8(rgba.val[0]));
                uint16x8_t r_hi = vmovl_u8(vget_high_u8(rgba.val[0]));
                uint16x8_t g_lo = vmovl_u8(vget_low_u8(rgba.val[1]));
                uint16x8_t g_hi = vmovl_u8(vget_high_u8(rgba.val[1]));
                uint16x8_t b_lo = vmovl_u8(vget_low_u8(rgba.val[2]));
                uint16x8_t b_hi = vmovl_u8(vget_high_u8(rgba.val[2]));

                uint32x4_t y0 = vmlal_u16(bias, vget_low_u16(r_lo), w_r);
                y0 = vmlal_u16(y0, vget_low_u16(g_lo), w_g);
                y0 = vmlal_u16(y0, vget_low_u16(b_lo), w_b);
                uint32x4_t y1 = vmlal_u16(bias, vget_high_u16(r_lo), w_r);
                y1 = vmlal_u16(y1, vget_high_u16(g_lo), w_g);
                y1 = vmlal_u16(y1, vget_high_u16(b_lo), w_b);
                uint32x4_t y2 = vmlal_u16(bias, vget_low_u16(r_hi), w_r);
                y2 = vmlal_u16(y2, vget_low_u16(g_hi), w_g);
                y2 = vmlal_u16(y2, vget_low_u16(b_hi), w_b);
                uint32x4_t y3 = vmlal_u16(bias, vget_high_u16(r_hi), w_r);
                y3 = vmlal_u16(y3, vget_high_u16(g_hi), w_g);
                y3 = vmlal_u16(y3, vget_high_u16(b_hi), w_b);

                uint16x8_t luma_lo = vcombine_u16(vshrn_n_u32(y0, 14), vshrn_n_u32(y1, 14));
                uint16x8_t luma_hi = vcombine_u16(vshrn_n_u32(y2, 14), vshrn_n_u32(y3, 14));
                uint8x16_t luma = vcombine_u8(vmovn_u16(luma_lo), vmovn_u16(luma_hi));
                vst1q_u8(out, luma);

                v_sum = vpadalq_u16(v_sum, luma_lo);
                v_sum = vpadalq_u16(v_sum, luma_hi);
                v_sq = vmlal_u16(v_sq, vget_low_u16(luma_lo), vget_low_u16(luma_lo));
                v_sq = vmlal_u16(v_sq, vget_high_u16(luma_lo), vget_high_u16(luma_lo));
                v_sq = vmlal_u16(v_sq, vget_low_u16(luma_hi), vget_low_u16(luma_hi));
                v_sq = vmlal_u16(v_sq, vget_high_u16(luma_hi), vget_high_u16(luma_hi));
            }
            uint32_t tmp[4];
            vst1q_u32(tmp, v_sum);
            sum[0] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
            vst1q_u32(tmp, v_sq);
            sq[0] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        } else {
            uint32x4_t s0 = vdupq_n_u32(0), s1 = vdupq_n_u32(0), s2 = vdupq_n_u32(0);
            uint32x4_t q0 = vdupq_n_u32(0), q1 = vdupq_n_u32(0), q2 = vdupq_n_u32(0);
            for (; x + 16 <= width; x += 16, p += 64, out += 48) {
                uint8x16x4_t rgba = vld4q_u8(p);
                uint8x16x3_t rgb = {{rgba.val[0], rgba.val[1], rgba.val[2]}};
                vst3q_u8(out, rgb);
                for (int c = 0; c < 3; ++c) {
                    uint16x8_t lo = vmovl_u8(vget_low_u8(rgb.val[c]));
                    uint16x8_t hi = vmovl_u8(vget_high_u8(rgb.val[c]));
                    uint32x4_t *vs = c == 0 ? &s0 : (c == 1 ? &s1 : &s2);
                    uint32x4_t *vq = c == 0 ? &q0 : (c == 1 ? &q1 : &q2);
                    *vs = vpadalq_u16(*vs, lo);
                    *vs = vpadalq_u16(*vs, hi);
                    *vq = vmlal_u16(*vq, vget_low_u16(lo), vget_low_u16(lo));
                    *vq = vmlal_u16(*vq, vget_high_u16(lo), vget_high_u16(lo));
                    *vq = vmlal_u16(*vq, vget_low_u16(hi), vget_low_u16(hi));
                    *vq = vmlal_u16(*vq, vget_high_u16(hi), vget_high_u16(hi));
                }
            }
            uint32_t tmp[4];
            vst1q_u32(tmp, s0); sum[0] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
            vst1q_u32(tmp, s1); sum[1] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
            vst1q_u32(tmp, s2); sum[2] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
            vst1q_u32(tmp, q0); sq[0] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
            vst1q_u32(tmp, q1); sq[1] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
            vst1q_u32(tmp, q2); sq[2] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        }
    }
#endif
    for (; x < width; ++x, p += pixel_stride) {
        if (color) {
            for (int c = 0; c < 3; ++c) {
                int v = p[c];
                *out++ = (uint8_t) v;
                sum[c] += v;
                sq[c] += v * v;
            }
        } else {
            int v = (4899 * p[0] + 9617 * p[1] + 1868 * p[2] + 8192) >> 14;
            *out++ = (uint8_t) v;
            sum[0] += v;
            sq[0] += v * v;
        }
    }
}

static void finalize_stats(Image *image, const int64_t sum[CHANNELS], const int64_t sq[CHANNELS]) {
    const int64_t n = (int64_t) image->w * image->h;
    image->black = image->flat = true;
    for (int c = 0; c < image->c; ++c) {
        double mean = (double) sum[c] / n;
        image->flat &= (double) sq[c] / n - mean * mean < 1.0;
        image->black &= sum[c] == 0;
    }
}

static jlong create_from_rgba_memory(JNIEnv *env, const uint8_t *base, int full_w, int full_h,
                                     int pixel_stride, int row_stride,
                                     int roi_l, int roi_t, int roi_r, int roi_b, jboolean color) {
    if (roi_l < 0 || roi_t < 0 || roi_r > full_w || roi_b > full_h ||
        roi_r <= roi_l || roi_b <= roi_t || pixel_stride < 4) {
        return fail(env, "Invalid ROI or pixel stride");
    }
    int w = roi_r - roi_l;
    int h = roi_b - roi_t;
    Image *image = allocate_img(w, h, color ? 3 : 1, roi_l, roi_t);
    if (!image) return fail(env, "Not enough memory for matcher pixels");

    int64_t sum[CHANNELS] = {0}, sq[CHANNELS] = {0};
    uint8_t *out = image->px;
    const size_t row_out_stride = (size_t) w * image->c;
    for (int y = 0; y < h; ++y) {
        const uint8_t *p = base + (size_t) (roi_t + y) * (size_t) row_stride +
                           (size_t) roi_l * (size_t) pixel_stride;
        convert_rgba_row(p, pixel_stride, w, color != 0, out, sum, sq);
        out += row_out_stride;
    }
    finalize_stats(image, sum, sq);
    return (jlong) (intptr_t) image;
}

JNIEXPORT jlong JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_create(
        JNIEnv *env, jobject self, jobject bitmap, jboolean color) {
    (void) self;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.stride < 4ull * info.width ||
        (uint64_t) info.width * info.height > MAX_PIXELS) {
        return fail(env, "Unsupported bitmap format or size");
    }
    void *data;
    if (AndroidBitmap_lockPixels(env, bitmap, &data) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return fail(env, "Cannot read bitmap pixels");
    }
    jlong handle = create_from_rgba_memory(env, (const uint8_t *) data, (int) info.width, (int) info.height,
                                           4, (int) info.stride, 0, 0, (int) info.width, (int) info.height, color);
    AndroidBitmap_unlockPixels(env, bitmap);
    return handle;
}

JNIEXPORT jlong JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_createRoi(
        JNIEnv *env, jobject self, jobject bitmap,
        jint roi_l, jint roi_t, jint roi_r, jint roi_b, jboolean color) {
    (void) self;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.stride < 4ull * info.width ||
        (uint64_t) info.width * info.height > MAX_PIXELS) {
        return fail(env, "Unsupported bitmap format or size");
    }
    void *data;
    if (AndroidBitmap_lockPixels(env, bitmap, &data) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return fail(env, "Cannot read bitmap pixels");
    }
    jlong handle = create_from_rgba_memory(env, (const uint8_t *) data, (int) info.width, (int) info.height,
                                           4, (int) info.stride, roi_l, roi_t, roi_r, roi_b, color);
    AndroidBitmap_unlockPixels(env, bitmap);
    return handle;
}

JNIEXPORT jlong JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_createFromRgba(
        JNIEnv *env, jobject self, jobject buffer, jint full_w, jint full_h,
        jint pixel_stride, jint row_stride,
        jint roi_l, jint roi_t, jint roi_r, jint roi_b, jboolean color) {
    (void) self;
    if (!buffer) return fail(env, "Null RGBA buffer");
    const uint8_t *base = (const uint8_t *) (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!base || capacity <= 0) return fail(env, "Buffer is not direct");
    if (roi_r > full_w || roi_b > full_h || roi_l < 0 || roi_t < 0 ||
        roi_r <= roi_l || roi_b <= roi_t || pixel_stride < 4) {
        return fail(env, "Invalid ROI");
    }
    uint64_t needed = (uint64_t) (roi_b - 1) * (uint64_t) row_stride +
                      (uint64_t) (roi_r - 1) * (uint64_t) pixel_stride + 4ULL;
    if ((uint64_t) capacity < needed) return fail(env, "RGBA buffer smaller than expected");
    return create_from_rgba_memory(env, base, full_w, full_h, pixel_stride, row_stride,
                                   roi_l, roi_t, roi_r, roi_b, color);
}

JNIEXPORT void JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_destroy(
        JNIEnv *env, jobject self, jlong handle) {
    (void) env; (void) self;
    free((Image *) (intptr_t) handle);
}

JNIEXPORT jboolean JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_sameRegion(
        JNIEnv *env, jobject self, jlong a_handle, jlong b_handle,
        jint left, jint top, jint right, jint bottom) {
    (void) env; (void) self;
    const Image *a = (const Image *) (intptr_t) a_handle;
    const Image *b = (const Image *) (intptr_t) b_handle;
    if (!a || !b || a->c != b->c) return JNI_FALSE;
    int al = left - a->origin_x, at = top - a->origin_y, ar = right - a->origin_x, ab = bottom - a->origin_y;
    int bl = left - b->origin_x, bt = top - b->origin_y, br = right - b->origin_x, bb = bottom - b->origin_y;
    if (al < 0 || at < 0 || ar > a->w || ab > a->h ||
        bl < 0 || bt < 0 || br > b->w || bb > b->h || ar <= al || ab <= at) {
        return JNI_FALSE;
    }
    int w = ar - al, h = ab - at;
    int step_x = max_i(1, w / 24);
    int step_y = max_i(1, h / 24);
    const int c = a->c;
    for (int y = 0; y < h; y += step_y) {
        const uint8_t *pa = pixel(a, al, at + y);
        const uint8_t *pb = pixel(b, bl, bt + y);
        for (int x = 0; x < w; x += step_x) {
            for (int ch = 0; ch < c; ++ch) {
                int diff = (int) pa[x * c + ch] - (int) pb[x * c + ch];
                if (diff < -1 || diff > 1) return JNI_FALSE;
            }
        }
    }
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_gpuCreate(JNIEnv *env, jobject self) {
    (void) env; (void) self;
    return (jlong) (intptr_t) gpu_create();
}

JNIEXPORT void JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_gpuDestroy(
        JNIEnv *env, jobject self, jlong gpu_handle) {
    (void) env; (void) self;
    gpu_destroy((GpuContext *) (intptr_t) gpu_handle);
}

// Area averaging when shrinking, bilinear interpolation when enlarging.
static bool resize_img(const Image *input, Image *out, int64_t deadline) {
    const double sx = (double) input->w / out->w, sy = (double) input->h / out->h;
    for (int y = 0; y < out->h; ++y) {
        if (millis() >= deadline) return false;
        for (int x = 0; x < out->w; ++x) {
            double v[CHANNELS] = {0};
            if (sx >= 1 && sy >= 1) {
                double l = x * sx, r = (x + 1) * sx, t = y * sy, b = (y + 1) * sy;
                for (int iy = (int) t; iy < min_i((int) ceil(b), input->h); ++iy) {
                    double wy = fmin(iy + 1, b) - fmax(iy, t);
                    for (int ix = (int) l; ix < min_i((int) ceil(r), input->w); ++ix) {
                        double weight = wy * (fmin(ix + 1, r) - fmax(ix, l));
                        const uint8_t *p = pixel(input, ix, iy);
                        for (int c = 0; c < out->c; ++c) v[c] += p[c] * weight;
                    }
                }
                for (int c = 0; c < out->c; ++c) v[c] /= sx * sy;
            } else {
                double fx = fmax(0, (x + 0.5) * sx - 0.5), fy = fmax(0, (y + 0.5) * sy - 0.5);
                int ix = (int) fx, iy = (int) fy, jx = min_i(ix + 1, input->w - 1), jy = min_i(iy + 1, input->h - 1);
                fx -= ix; fy -= iy;
                for (int c = 0; c < out->c; ++c) {
                    v[c] = (1 - fy) * ((1 - fx) * pixel(input, ix, iy)[c] + fx * pixel(input, jx, iy)[c])
                         + fy * ((1 - fx) * pixel(input, ix, jy)[c] + fx * pixel(input, jx, jy)[c]);
                }
            }
            uint8_t *p = out->px + ((size_t) y * out->w + x) * out->c;
            for (int c = 0; c < out->c; ++c) p[c] = (uint8_t) fmin(255, v[c] + 0.5);
        }
    }
    return true;
}

static inline void measure(Stats *s, const uint8_t *p, const uint8_t *q, int c) {
    for (int i = 0; i < c; ++i) {
        s->sum[i] += p[i];
        s->square += p[i] * p[i];
        s->dot += p[i] * q[i];
    }
}

static inline double centered_square(const Stats *s, int c, double inv_n) {
    double energy = (double) s->square;
    for (int i = 0; i < c; ++i) energy -= (double) s->sum[i] * s->sum[i] * inv_n;
    return energy;
}

static inline double score_stats(const Stats *s, const Stats *t, int c, double inv_n, double variance, bool flat, bool coarse) {
    if (flat) {
        double error = (double) (s->square + t->square - 2 * s->dot);
        return coarse ? -error : 1.0 - sqrt(error * inv_n / c) / 255.0;
    }
    double energy = centered_square(s, c, inv_n);
    if (energy <= 1e-6 || variance <= 1e-6) return 0;
    double covariance = (double) s->dot;
    for (int i = 0; i < c; ++i) covariance -= (double) s->sum[i] * t->sum[i] * inv_n;
    double square = covariance * covariance / (energy * variance);
    if (coarse) return covariance < 0 ? -square : square;
    if (square >= 1.0 - 1e-12) return covariance < 0 ? -1.0 : 1.0;
    return covariance < 0 ? -sqrt(square) : sqrt(square);
}

static inline void measure_row(Stats *s, const uint8_t *p, const uint8_t *q, int w, int c) {
    int i = 0;
#if USE_NEON
    if (c == 1) {
        uint32x4_t v_sum = vdupq_n_u32(0), v_sq = vdupq_n_u32(0), v_dot = vdupq_n_u32(0);
        for (; i + 16 <= w; i += 16) {
            uint8x16_t vp = vld1q_u8(p + i);
            uint8x16_t vq = vld1q_u8(q + i);
            uint16x8_t p_lo = vmovl_u8(vget_low_u8(vp));
            uint16x8_t p_hi = vmovl_u8(vget_high_u8(vp));
            uint16x8_t q_lo = vmovl_u8(vget_low_u8(vq));
            uint16x8_t q_hi = vmovl_u8(vget_high_u8(vq));
            v_sum = vpadalq_u16(v_sum, p_lo);
            v_sum = vpadalq_u16(v_sum, p_hi);
            v_sq = vmlal_u16(v_sq, vget_low_u16(p_lo), vget_low_u16(p_lo));
            v_sq = vmlal_u16(v_sq, vget_high_u16(p_lo), vget_high_u16(p_lo));
            v_sq = vmlal_u16(v_sq, vget_low_u16(p_hi), vget_low_u16(p_hi));
            v_sq = vmlal_u16(v_sq, vget_high_u16(p_hi), vget_high_u16(p_hi));
            v_dot = vmlal_u16(v_dot, vget_low_u16(p_lo), vget_low_u16(q_lo));
            v_dot = vmlal_u16(v_dot, vget_high_u16(p_lo), vget_high_u16(q_lo));
            v_dot = vmlal_u16(v_dot, vget_low_u16(p_hi), vget_low_u16(q_hi));
            v_dot = vmlal_u16(v_dot, vget_high_u16(p_hi), vget_high_u16(q_hi));
        }
        uint32_t tmp[4];
        vst1q_u32(tmp, v_sum); s->sum[0] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        vst1q_u32(tmp, v_sq);  s->square += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        vst1q_u32(tmp, v_dot); s->dot += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
    } else {
        uint32x4_t s0 = vdupq_n_u32(0), s1 = vdupq_n_u32(0), s2 = vdupq_n_u32(0);
        uint32x4_t v_sq = vdupq_n_u32(0), v_dot = vdupq_n_u32(0);
        for (; i + 16 <= w; i += 16) {
            uint8x16x3_t vp = vld3q_u8(p + i * 3);
            uint8x16x3_t vq = vld3q_u8(q + i * 3);
            for (int ch = 0; ch < 3; ++ch) {
                uint16x8_t p_lo = vmovl_u8(vget_low_u8(vp.val[ch]));
                uint16x8_t p_hi = vmovl_u8(vget_high_u8(vp.val[ch]));
                uint16x8_t q_lo = vmovl_u8(vget_low_u8(vq.val[ch]));
                uint16x8_t q_hi = vmovl_u8(vget_high_u8(vq.val[ch]));
                uint32x4_t *vs = ch == 0 ? &s0 : (ch == 1 ? &s1 : &s2);
                *vs = vpadalq_u16(*vs, p_lo);
                *vs = vpadalq_u16(*vs, p_hi);
                v_sq = vmlal_u16(v_sq, vget_low_u16(p_lo), vget_low_u16(p_lo));
                v_sq = vmlal_u16(v_sq, vget_high_u16(p_lo), vget_high_u16(p_lo));
                v_sq = vmlal_u16(v_sq, vget_low_u16(p_hi), vget_low_u16(p_hi));
                v_sq = vmlal_u16(v_sq, vget_high_u16(p_hi), vget_high_u16(p_hi));
                v_dot = vmlal_u16(v_dot, vget_low_u16(p_lo), vget_low_u16(q_lo));
                v_dot = vmlal_u16(v_dot, vget_high_u16(p_lo), vget_high_u16(q_lo));
                v_dot = vmlal_u16(v_dot, vget_low_u16(p_hi), vget_low_u16(q_hi));
                v_dot = vmlal_u16(v_dot, vget_high_u16(p_hi), vget_high_u16(q_hi));
            }
        }
        uint32_t tmp[4];
        vst1q_u32(tmp, s0); s->sum[0] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        vst1q_u32(tmp, s1); s->sum[1] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        vst1q_u32(tmp, s2); s->sum[2] += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        vst1q_u32(tmp, v_sq);  s->square += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
        vst1q_u32(tmp, v_dot); s->dot += (int64_t) tmp[0] + tmp[1] + tmp[2] + tmp[3];
    }
#endif
    p += (size_t) i * c;
    q += (size_t) i * c;
    for (; i < w; ++i, p += c, q += c) measure(s, p, q, c);
}

bool matcher_verify(const Image *src, const Image *target, int x, int y, const Stats *stats,
                    double inv_n, double variance, bool flat, int64_t deadline, Peak *peak) {
    Stats s = {0};
    for (int j = 0; j < target->h; ++j) {
        if ((j & 31) == 0 && millis() >= deadline) return false;
        const uint8_t *p = pixel(src, x, y + j), *q = pixel(target, 0, j);
        measure_row(&s, p, q, target->w, src->c);
    }
    double value = score_stats(&s, stats, src->c, inv_n, variance, flat, false);
    keep_peak(peak, (Peak) {x, y, value});
    return true;
}

static void add_sample(Point *samples, int *n, Point p) {
    for (int i = 0; i < *n; ++i) if (samples[i].x == p.x && samples[i].y == p.y) return;
    samples[(*n)++] = p;
}

typedef struct {
    const Image *src, *target;
    int left, top, w, h, count;
    bool flat;
    int64_t deadline;
    Stats full, sampled;
    double inv_n, variance, sample_inv, sample_variance;
    size_t offsets[SAMPLES];
    uint8_t values[SAMPLES][CHANNELS];
    atomic_int next_tile, last_tile;
    Peak peaks[TILES];
} CoarseSearch;

static bool skip_tile(const CoarseSearch *work, int tile) {
    return tile > atomic_load_explicit(&work->last_tile, memory_order_relaxed) || millis() >= work->deadline;
}

static bool search_tile(CoarseSearch *work, int tile) {
    const int ty = tile / GRID, tx = tile % GRID, c = work->target->c;
    const int x0 = work->left + work->w * tx / GRID, x1 = work->left + work->w * (tx + 1) / GRID;
    const int y0 = work->top + work->h * ty / GRID, y1 = work->top + work->h * (ty + 1) / GRID;
    Peak candidates[SHORTLIST];
    for (int k = 0; k < SHORTLIST; ++k) candidates[k] = (Peak) {.score = -INFINITY};
    for (int y = y0; y < y1 && x0 < x1; ++y) {
        if (skip_tile(work, tile)) return false;
        for (int x = x0; x < x1; ++x) {
            const uint8_t *p = pixel(work->src, x, y);
            Stats s = {0};
            if (c == 1) {
                for (int i = 0; i < work->count; ++i) measure(&s, p + work->offsets[i], work->values[i], 1);
            } else {
                for (int i = 0; i < work->count; ++i) measure(&s, p + work->offsets[i], work->values[i], 3);
            }
            const double value = score_stats(&s, &work->sampled, c, work->sample_inv, work->sample_variance, work->flat, true);
            if (value <= candidates[SHORTLIST - 1].score) continue;
            int k = SHORTLIST - 1;
            while (k > 0 && value > candidates[k - 1].score) { candidates[k] = candidates[k - 1]; --k; }
            candidates[k] = (Peak) {x, y, value};
        }
    }
    Peak peak = {.score = -INFINITY};
    for (int k = 0; k < SHORTLIST && isfinite(candidates[k].score); ++k) {
        if (skip_tile(work, tile) ||
            !matcher_verify(work->src, work->target, candidates[k].x, candidates[k].y, &work->full,
                            work->inv_n, work->variance, work->flat, work->deadline, &peak)) return false;
        if (peak.score >= 1) break;
    }
    work->peaks[tile] = peak;
    return true;
}

static void *search_tiles(void *arg) {
    CoarseSearch *work = arg;
    for (;;) {
        int tile = atomic_fetch_add_explicit(&work->next_tile, 1, memory_order_relaxed);
        if (skip_tile(work, tile) || !search_tile(work, tile)) return NULL;
        if (work->peaks[tile].score >= 1) {
            int last = atomic_load_explicit(&work->last_tile, memory_order_relaxed);
            while (tile < last && !atomic_compare_exchange_weak_explicit(&work->last_tile, &last, tile,
                    memory_order_relaxed, memory_order_relaxed)) {}
            return NULL;
        }
    }
}

static int search_coarse(CoarseSearch *work, Peak *peak) {
    uint64_t samples = (uint64_t) work->w * work->h * work->count * work->target->c;
    int workers = 1;
    if (samples >= 2 * SAMPLES_PER_WORKER) {
        cpu_set_t cpus;
        if (sched_getaffinity(0, sizeof(cpus), &cpus) == 0)
            workers = min_i(min_i(CPU_COUNT(&cpus), MAX_WORKERS), (int) (samples / SAMPLES_PER_WORKER));
    }
    pthread_t helpers[MAX_WORKERS - 1];
    int started = 0;
    while (started + 1 < workers && pthread_create(&helpers[started], NULL, search_tiles, work) == 0) ++started;
    search_tiles(work);
    for (int i = 0; i < started; ++i) pthread_join(helpers[i], NULL);
    if (millis() >= work->deadline) return -1;
    const int last = atomic_load_explicit(&work->last_tile, memory_order_relaxed);
    peak->score = -INFINITY;
    for (int tile = 0; tile <= last; ++tile) keep_peak(peak, work->peaks[tile]);
    return 1;
}

static Image *downsample_2x(const Image *src, int left, int top, int w, int h) {
    int dw = w / 2, dh = h / 2;
    if (dw < 2 || dh < 2) return NULL;
    Image *out = allocate_img(dw, dh, src->c, 0, 0);
    if (!out) return NULL;
    const int c = src->c;
    for (int y = 0; y < dh; ++y) {
        const uint8_t *r0 = pixel(src, left, top + y * 2);
        const uint8_t *r1 = pixel(src, left, top + y * 2 + 1);
        uint8_t *dst = out->px + (size_t) y * dw * c;
        for (int x = 0; x < dw; ++x) {
            const uint8_t *p0 = r0 + (size_t) x * 2 * c;
            const uint8_t *p1 = r1 + (size_t) x * 2 * c;
            for (int ch = 0; ch < c; ++ch) {
                dst[x * c + ch] = (uint8_t) ((p0[ch] + p0[c + ch] + p1[ch] + p1[c + ch] + 2) >> 2);
            }
        }
    }
    return out;
}

static void build_samples(const Image *src, const Image *target, const Point extrema[2 * CHANNELS],
                          Point points[SAMPLES], int *count, CoarseSearch *work) {
    int n = 0, nx = min_i(GRID, target->w), ny = min_i(GRID, target->h);
    for (int y = 0; y < ny; ++y) for (int x = 0; x < nx; ++x) {
        add_sample(points, &n, (Point) {(2 * x + 1) * target->w / (2 * nx), (2 * y + 1) * target->h / (2 * ny)});
    }
    for (int i = 0; i < 2 * target->c; ++i) add_sample(points, &n, extrema[i]);
    *count = n;
    work->count = n;
    work->sample_inv = 1.0 / n;
    memset(&work->sampled, 0, sizeof(work->sampled));
    for (int i = 0; i < n; ++i) {
        const uint8_t *p = pixel(target, points[i].x, points[i].y);
        memcpy(work->values[i], p, (size_t) target->c);
        work->offsets[i] = ((size_t) points[i].y * src->w + points[i].x) * target->c;
        measure(&work->sampled, p, p, target->c);
    }
    work->sample_variance = centered_square(&work->sampled, target->c, work->sample_inv);
}

static void compute_target_stats(const Image *target, bool need_extrema, Stats *full, Point extrema[2 * CHANNELS]) {
    memset(full, 0, sizeof(*full));
    uint8_t lows[CHANNELS] = {255, 255, 255}, highs[CHANNELS] = {0};
    for (int y = 0; y < target->h; ++y) {
        const uint8_t *p = pixel(target, 0, y);
        measure_row(full, p, p, target->w, target->c);
        if (need_extrema) {
            for (int x = 0; x < target->w; ++x, p += target->c) {
                for (int i = 0; i < target->c; ++i) {
                    if (p[i] < lows[i]) { lows[i] = p[i]; extrema[2 * i] = (Point) {x, y}; }
                    if (p[i] > highs[i]) { highs[i] = p[i]; extrema[2 * i + 1] = (Point) {x, y}; }
                }
            }
        }
    }
}

static int search_pyramid(const Image *src, const Image *target, int left, int top, int w, int h,
                          const Stats *full, double inv_n, double variance, bool flat,
                          int64_t deadline, Peak *peak) {
    int region_w = w + target->w - 1;
    int region_h = h + target->h - 1;
    Image *d_src = downsample_2x(src, left, top, region_w, region_h);
    Image *d_tgt = downsample_2x(target, 0, 0, target->w, target->h);
    if (!d_src || !d_tgt) {
        free(d_src);
        free(d_tgt);
        return -2;
    }
    int dw = d_src->w - d_tgt->w + 1;
    int dh = d_src->h - d_tgt->h + 1;
    if (dw <= 0 || dh <= 0) {
        free(d_src);
        free(d_tgt);
        return -2;
    }
    Stats d_full;
    Point d_extrema[2 * CHANNELS] = {{0}};
    compute_target_stats(d_tgt, true, &d_full, d_extrema);
    double d_inv_n = 1.0 / ((double) d_tgt->w * d_tgt->h);
    double d_var = centered_square(&d_full, d_tgt->c, d_inv_n);
    CoarseSearch work = {
        .src = d_src, .target = d_tgt, .left = 0, .top = 0, .w = dw, .h = dh,
        .flat = flat, .deadline = deadline, .full = d_full, .inv_n = d_inv_n, .variance = d_var,
        .next_tile = 0, .last_tile = TILES - 1,
    };
    Point d_points[SAMPLES];
    int d_count = 0;
    build_samples(d_src, d_tgt, d_extrema, d_points, &d_count, &work);

    Peak dummy = {.score = -INFINITY};
    int status = search_coarse(&work, &dummy);
    if (status == 1) {
        // Refine top tile candidates in a 3x3 neighborhood at full resolution.
        Peak best_tiles[16];
        int n_best = 0;
        for (int t = 0; t < TILES; ++t) {
            Peak tp = work.peaks[t];
            if (!isfinite(tp.score)) continue;
            if (n_best < 16) {
                int k = n_best++;
                while (k > 0 && tp.score > best_tiles[k - 1].score) { best_tiles[k] = best_tiles[k - 1]; --k; }
                best_tiles[k] = tp;
            } else if (tp.score > best_tiles[15].score) {
                int k = 15;
                while (k > 0 && tp.score > best_tiles[k - 1].score) { best_tiles[k] = best_tiles[k - 1]; --k; }
                best_tiles[k] = tp;
            }
        }
        peak->score = -INFINITY;
        for (int k = 0; k < n_best; ++k) {
            int cx = left + best_tiles[k].x * 2;
            int cy = top + best_tiles[k].y * 2;
            int rx0 = max_i(left, cx - 1), rx1 = min_i(left + w - 1, cx + 1);
            int ry0 = max_i(top, cy - 1), ry1 = min_i(top + h - 1, cy + 1);
            for (int ry = ry0; ry <= ry1; ++ry) {
                for (int rx = rx0; rx <= rx1; ++rx) {
                    if (!matcher_verify(src, target, rx, ry, full, inv_n, variance, flat, deadline, peak)) {
                        free(d_src);
                        free(d_tgt);
                        return -1;
                    }
                    if (peak->score >= 1.0) {
                        free(d_src);
                        free(d_tgt);
                        return 1;
                    }
                }
            }
        }
    }
    free(d_src);
    free(d_tgt);
    return status;
}

static int search_cpu(const Image *src, const Image *target, int left, int top, int right, int bottom,
                      bool flat, int64_t deadline, Peak *peak) {
    const int w = right - left - target->w + 1, h = bottom - top - target->h + 1, c = target->c;
    if (w <= 0 || h <= 0 || src->black) return 0;
    const double inv_n = 1.0 / ((double) target->w * target->h);
    const bool exhaustive = (uint64_t) w * h * target->w * target->h * c <= EXACT_WORK;
    Stats full;
    Point extrema[2 * CHANNELS] = {{0}};
    compute_target_stats(target, !exhaustive, &full, extrema);
    if (millis() >= deadline) return -1;
    const double variance = centered_square(&full, c, inv_n);
    peak->score = -INFINITY;
    if (exhaustive) {
        for (int y = top; y < top + h; ++y) for (int x = left; x < left + w; ++x) {
            if (!matcher_verify(src, target, x, y, &full, inv_n, variance, flat, deadline, peak)) return -1;
            if (peak->score >= 1) return 1;
        }
        return 1;
    }

    if (w >= 48 && h >= 48 && target->w >= 24 && target->h >= 24) {
        int p_status = search_pyramid(src, target, left, top, w, h, &full, inv_n, variance, flat, deadline, peak);
        if (p_status != -2) return p_status;
    }

    CoarseSearch work = {
        .src = src, .target = target, .left = left, .top = top, .w = w, .h = h,
        .flat = flat, .deadline = deadline, .full = full, .inv_n = inv_n, .variance = variance,
        .next_tile = 0, .last_tile = TILES - 1,
    };
    Point points[SAMPLES];
    int count = 0;
    build_samples(src, target, extrema, points, &count, &work);
    return search_coarse(&work, peak);
}

static int search_backend(GpuContext *gpu, int backend_mode, const Image *src, const Image *target,
                          int left, int top, int right, int bottom, bool flat, int64_t deadline,
                          Peak *peak, bool *used_gpu) {
    *used_gpu = false;
    const int w = right - left - target->w + 1, h = bottom - top - target->h + 1, c = target->c;
    if (w <= 0 || h <= 0 || src->black) return 0;

    // backend_mode: 0 = AUTO, 1 = GPU, 2 = CPU
    bool try_gpu = gpu != NULL && (backend_mode == 1 ||
        (backend_mode == 0 && (uint64_t) w * h * target->w * target->h * c > 2000000ULL));
    if (try_gpu) {
        const double inv_n = 1.0 / ((double) target->w * target->h);
        Stats full;
        Point extrema[2 * CHANNELS] = {{0}};
        compute_target_stats(target, true, &full, extrema);
        if (millis() >= deadline) return -1;
        const double variance = centered_square(&full, c, inv_n);
        CoarseSearch work = {.src = src, .target = target};
        Point points[SAMPLES];
        int count = 0;
        build_samples(src, target, extrema, points, &count, &work);
        int g_status = gpu_search_coarse(gpu, src, target, left, top, w, h, points, count,
                                         &full, inv_n, variance,
                                         &work.sampled, work.sample_inv, work.sample_variance,
                                         flat, deadline, peak);
        if (g_status != -2) {
            *used_gpu = true;
            return g_status;
        }
    }
    return search_cpu(src, target, left, top, right, bottom, flat, deadline, peak);
}

JNIEXPORT jint JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_find(
        JNIEnv *env, jobject self, jlong frame, jlong pattern, jlong gpu_handle, jint backend_mode,
        jint left, jint top, jint right, jint bottom,
        jint width, jint height, jlong budget, jdoubleArray result) {
    (void) self;
    const Image *src = (const Image *) (intptr_t) frame;
    const Image *target = (const Image *) (intptr_t) pattern;
    GpuContext *gpu = (GpuContext *) (intptr_t) gpu_handle;
    if (!src || !target || src->black || src->c != target->c) return 0;

    int local_l = left - src->origin_x;
    int local_t = top - src->origin_y;
    int local_r = right - src->origin_x;
    int local_b = bottom - src->origin_y;
    if (local_l < 0 || local_t < 0 || local_r > src->w || local_b > src->h ||
        local_r <= local_l || local_b <= local_t ||
        width < 2 || height < 2 || width > local_r - local_l || height > local_b - local_t) {
        return 0;
    }
    if (budget <= 0) return -1;
    int64_t deadline = millis() + (budget < 3000 ? budget : 3000);
    Image *scaled = NULL;
    const Image *input = target;
    if (width != target->w || height != target->h) {
        scaled = allocate_img(width, height, target->c, 0, 0);
        if (!scaled) { fail(env, "Not enough memory to resize template"); return 0; }
        if (!resize_img(target, scaled, deadline)) { free(scaled); return -1; }
        input = scaled;
    }
    Peak peak = {0};
    bool used_gpu = false;
    int status = search_backend(gpu, backend_mode, src, input, local_l, local_t, local_r, local_b,
                                target->flat, deadline, &peak, &used_gpu);
    free(scaled);
    if (millis() >= deadline) return -1;
    if (status == 1) {
        const jdouble values[4] = {
            (jdouble) (peak.x + src->origin_x),
            (jdouble) (peak.y + src->origin_y),
            peak.score,
            used_gpu ? 1.0 : 0.0
        };
        (*env)->SetDoubleArrayRegion(env, result, 0, 4, values);
    }
    return status;
}
