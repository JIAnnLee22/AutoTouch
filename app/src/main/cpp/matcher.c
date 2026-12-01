#define _GNU_SOURCE
#include <android/bitmap.h>
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define CHANNELS 3
#define GRID 8
#define SAMPLES (GRID * GRID + 2 * CHANNELS)
#define SHORTLIST 4
#define EXACT_WORK 24000000
#define TILES (GRID * GRID)
#define MAX_WORKERS 3
#define SAMPLES_PER_WORKER 12000000
#define MAX_PIXELS (32u * 1024 * 1024)

typedef struct {
    int w, h, c;
    bool black, flat;
    uint8_t px[];
} Image;

typedef struct {
    int64_t sum[CHANNELS], square, dot;
} Stats;

typedef struct { int x, y; double score; } Peak;
typedef struct { int x, y; } Point;

static int64_t millis(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t) t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static Image *allocate(int w, int h, int c) {
    if (w <= 0 || h <= 0 || (uint64_t) w * h > MAX_PIXELS) return NULL;
    Image *image = malloc(sizeof(*image) + (size_t) w * h * c);
    if (image) *image = (Image) {.w = w, .h = h, .c = c};
    return image;
}

static const uint8_t *pixel(const Image *image, int x, int y) {
    return image->px + ((size_t) y * image->w + x) * image->c;
}

static int min(int a, int b) { return a < b ? a : b; }

static jlong fail(JNIEnv *env, const char *message) {
    jclass type = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (type) (*env)->ThrowNew(env, type, message);
    return 0;
}

JNIEXPORT jlong JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_create(
        JNIEnv *env, jobject self, jobject bitmap, jboolean color) {
    (void) self;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.stride < 4ull * info.width ||
        (uint64_t) info.width * info.height > MAX_PIXELS) return fail(env, "Unsupported bitmap format or size");
    Image *image = allocate((int) info.width, (int) info.height, color ? 3 : 1);
    if (!image) return fail(env, "Not enough memory for matcher pixels");
    void *data;
    if (AndroidBitmap_lockPixels(env, bitmap, &data) != ANDROID_BITMAP_RESULT_SUCCESS) {
        free(image);
        return fail(env, "Cannot read bitmap pixels");
    }
    int64_t sum[CHANNELS] = {0}, sq[CHANNELS] = {0};
    uint8_t *out = image->px;
    for (int y = 0; y < image->h; ++y) {
        const uint8_t *p = (const uint8_t *) data + (size_t) y * info.stride;
        for (int x = 0; x < image->w; ++x, p += 4) {
            if (color) {
                for (int c = 0; c < 3; ++c) {
                    int v = p[c];
                    *out++ = (uint8_t) v;
                    sum[c] += v;
                    sq[c] += v * v;
                }
            } else {
                // BT.601 luminance, rounded to the closest byte.
                int v = (4899 * p[0] + 9617 * p[1] + 1868 * p[2] + 8192) >> 14;
                *out++ = (uint8_t) v;
                sum[0] += v;
                sq[0] += v * v;
            }
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    const int64_t n = (int64_t) image->w * image->h;
    image->black = image->flat = true;
    for (int c = 0; c < image->c; ++c) {
        double mean = (double) sum[c] / n;
        image->flat &= (double) sq[c] / n - mean * mean < 1.0;
        image->black &= sum[c] == 0;
    }
    return (jlong) (intptr_t) image;
}

JNIEXPORT void JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_destroy(
        JNIEnv *env, jobject self, jlong handle) {
    (void) env; (void) self;
    free((Image *) (intptr_t) handle);
}

// Area averaging when shrinking, bilinear interpolation when enlarging.
static bool resize(const Image *input, Image *out, int64_t deadline) {
    const double sx = (double) input->w / out->w, sy = (double) input->h / out->h;
    for (int y = 0; y < out->h; ++y) {
        if (millis() >= deadline) return false;
        for (int x = 0; x < out->w; ++x) {
            double v[CHANNELS] = {0};
            if (sx >= 1 && sy >= 1) {
                double l = x * sx, r = (x + 1) * sx, t = y * sy, b = (y + 1) * sy;
                for (int iy = (int) t; iy < min((int) ceil(b), input->h); ++iy) {
                    double wy = fmin(iy + 1, b) - fmax(iy, t);
                    for (int ix = (int) l; ix < min((int) ceil(r), input->w); ++ix) {
                        double weight = wy * (fmin(ix + 1, r) - fmax(ix, l));
                        const uint8_t *p = pixel(input, ix, iy);
                        for (int c = 0; c < out->c; ++c) v[c] += p[c] * weight;
                    }
                }
                for (int c = 0; c < out->c; ++c) v[c] /= sx * sy;
            } else {
                double fx = fmax(0, (x + 0.5) * sx - 0.5), fy = fmax(0, (y + 0.5) * sy - 0.5);
                int ix = (int) fx, iy = (int) fy, jx = min(ix + 1, input->w - 1), jy = min(iy + 1, input->h - 1);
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

static inline double score(const Stats *s, const Stats *t, int c, double inv_n, double variance, bool flat, bool coarse) {
    if (flat) {
        // Squared error suffices for coarse ranking; report normalized RMSE only for full pixels.
        double error = (double) (s->square + t->square - 2 * s->dot);
        return coarse ? -error : 1.0 - sqrt(error * inv_n / c) / 255.0;
    }
    double energy = centered_square(s, c, inv_n);
    if (energy <= 1e-6 || variance <= 1e-6) return 0;
    double covariance = (double) s->dot;
    for (int i = 0; i < c; ++i) covariance -= (double) s->sum[i] * t->sum[i] * inv_n;
    // Signed squared correlation preserves ranking while avoiding sqrt for every coarse window.
    double square = covariance * covariance / (energy * variance);
    if (coarse) return covariance < 0 ? -square : square;
    if (square >= 1.0 - 1e-12) return covariance < 0 ? -1.0 : 1.0;
    return covariance < 0 ? -sqrt(square) : sqrt(square);
}

static void keep_peak(Peak *best, Peak next) {
    if (next.score > best->score ||
        (next.score == best->score && (next.y < best->y || (next.y == best->y && next.x < best->x))))
        *best = next;
}

static bool verify(const Image *src, const Image *target, int x, int y, const Stats *stats,
                   double inv_n, double variance, bool flat, int64_t deadline, Peak *peak) {
    Stats s = {0};
    for (int j = 0; j < target->h; ++j) {
        if ((j & 31) == 0 && millis() >= deadline) return false;
        const uint8_t *p = pixel(src, x, y + j), *q = pixel(target, 0, j);
        for (int i = 0; i < target->w; ++i, p += src->c, q += src->c) measure(&s, p, q, src->c);
    }
    double value = score(&s, stats, src->c, inv_n, variance, flat, false);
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
            // Separate the hot loops so the compiler sees a fixed channel count.
            if (c == 1) {
                for (int i = 0; i < work->count; ++i) measure(&s, p + work->offsets[i], work->values[i], 1);
            } else {
                for (int i = 0; i < work->count; ++i) measure(&s, p + work->offsets[i], work->values[i], 3);
            }
            const double value = score(&s, &work->sampled, c, work->sample_inv, work->sample_variance, work->flat, true);
            if (value <= candidates[SHORTLIST - 1].score) continue;
            int k = SHORTLIST - 1;
            while (k > 0 && value > candidates[k-1].score) { candidates[k] = candidates[k-1]; --k; }
            candidates[k] = (Peak) {x, y, value};
        }
    }
    Peak peak = {.score = -INFINITY};
    for (int k = 0; k < SHORTLIST && isfinite(candidates[k].score); ++k) {
        if (skip_tile(work, tile) ||
            !verify(work->src, work->target, candidates[k].x, candidates[k].y, &work->full,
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
            // Skip only later tiles. The earliest perfect tile still wins, regardless of scheduling.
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
            workers = min(min(CPU_COUNT(&cpus), MAX_WORKERS), (int) (samples / SAMPLES_PER_WORKER));
    }
    pthread_t helpers[MAX_WORKERS - 1];
    int started = 0;
    // Helpers inherit the recognition thread's background scheduling. On creation failure, the
    // caller and any already-started helpers still cover the same queue and deadline.
    while (started + 1 < workers && pthread_create(&helpers[started], NULL, search_tiles, work) == 0) ++started;
    search_tiles(work);
    for (int i = 0; i < started; ++i) pthread_join(helpers[i], NULL);
    if (millis() >= work->deadline) return -1;
    const int last = atomic_load_explicit(&work->last_tile, memory_order_relaxed);
    for (int tile = 0; tile <= last; ++tile) keep_peak(peak, work->peaks[tile]);
    return 1;
}

static int search(const Image *src, const Image *target, int left, int top, int right, int bottom,
                  bool flat, int64_t deadline, Peak *peak) {
    const int w = right - left - target->w + 1, h = bottom - top - target->h + 1, c = target->c;
    if (w <= 0 || h <= 0 || src->black) return 0;
    const double inv_n = 1.0 / ((double) target->w * target->h);
    const bool exhaustive = (uint64_t) w * h * target->w * target->h * c <= EXACT_WORK;
    Stats full = {0};
    Point extrema[2 * CHANNELS] = {{0}};
    uint8_t lows[CHANNELS] = {255, 255, 255}, highs[CHANNELS] = {0};
    for (int y = 0; y < target->h; ++y) {
        if ((y & 31) == 0 && millis() >= deadline) return -1;
        const uint8_t *p = pixel(target, 0, y);
        for (int x = 0; x < target->w; ++x, p += c) {
            measure(&full, p, p, c);
            if (!exhaustive) for (int i = 0; i < c; ++i) {
                if (p[i] < lows[i]) { lows[i] = p[i]; extrema[2*i] = (Point) {x, y}; }
                if (p[i] > highs[i]) { highs[i] = p[i]; extrema[2*i+1] = (Point) {x, y}; }
            }
        }
    }
    const double variance = centered_square(&full, c, inv_n);
    peak->score = -INFINITY;
    if (exhaustive) {
        for (int y = top; y < top + h; ++y) for (int x = left; x < left + w; ++x) {
            if (!verify(src, target, x, y, &full, inv_n, variance, flat, deadline, peak)) return -1;
            if (peak->score >= 1) return 1;
        }
        return 1;
    }

    // Score every top-left position using distributed samples. Keep several candidates per
    // screen tile to keep repeated details in one part of the screen from filling the shortlist.
    Point points[SAMPLES];
    int count = 0, nx = min(GRID, target->w), ny = min(GRID, target->h);
    for (int y = 0; y < ny; ++y) for (int x = 0; x < nx; ++x) {
        add_sample(points, &count, (Point) {(2*x+1)*target->w/(2*nx), (2*y+1)*target->h/(2*ny)});
    }
    for (int i = 0; i < 2*c; ++i) add_sample(points, &count, extrema[i]);
    CoarseSearch work = {
        .src = src, .target = target, .left = left, .top = top, .w = w, .h = h, .count = count,
        .flat = flat, .deadline = deadline, .full = full, .inv_n = inv_n, .variance = variance,
        .sample_inv = 1.0 / count, .next_tile = 0, .last_tile = TILES - 1,
    };
    for (int i = 0; i < count; ++i) {
        const uint8_t *p = pixel(target, points[i].x, points[i].y);
        memcpy(work.values[i], p, (size_t) c);
        work.offsets[i] = ((size_t) points[i].y * src->w + points[i].x) * c;
        measure(&work.sampled, p, p, c);
    }
    work.sample_variance = centered_square(&work.sampled, c, work.sample_inv);
    return search_coarse(&work, peak);
}

JNIEXPORT jint JNICALL Java_jiannlee22_funnytool_image_NativeMatcher_find(
        JNIEnv *env, jobject self, jlong frame, jlong pattern, jint left, jint top, jint right, jint bottom,
        jint width, jint height, jlong budget, jdoubleArray result) {
    (void) self;
    const Image *src = (const Image *) (intptr_t) frame, *target = (const Image *) (intptr_t) pattern;
    if (!src || !target || src->black || src->c != target->c || left < 0 || top < 0 ||
        right > src->w || bottom > src->h || right <= left || bottom <= top ||
        width < 2 || height < 2 || width > right-left || height > bottom-top) return 0;
    if (budget <= 0) return -1;
    int64_t deadline = millis() + (budget < 3000 ? budget : 3000);
    Image *scaled = NULL;
    const Image *input = target;
    if (width != target->w || height != target->h) {
        scaled = allocate(width, height, target->c);
        if (!scaled) { fail(env, "Not enough memory to resize template"); return 0; }
        if (!resize(target, scaled, deadline)) { free(scaled); return -1; }
        input = scaled;
    }
    Peak peak = {0};
    int status = search(src, input, left, top, right, bottom, target->flat, deadline, &peak);
    free(scaled);
    if (millis() >= deadline) return -1;
    if (status == 1) {
        const jdouble values[3] = {peak.x, peak.y, peak.score};
        (*env)->SetDoubleArrayRegion(env, result, 0, 3, values);
    }
    return status;
}
