#ifndef FUNNYTOOL_MATCHER_H
#define FUNNYTOOL_MATCHER_H

#include <stdbool.h>
#include <stdint.h>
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
    int origin_x, origin_y;
    uint64_t seq_id;
    bool black, flat;
    uint8_t px[];
} Image;

typedef struct {
    int64_t sum[CHANNELS], square, dot;
} Stats;

typedef struct { int x, y; double score; } Peak;
typedef struct { int x, y; } Point;

typedef struct GpuContext GpuContext;

static inline int64_t millis(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t) t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static inline const uint8_t *pixel(const Image *image, int x, int y) {
    return image->px + ((size_t) y * image->w + x) * image->c;
}

static inline void keep_peak(Peak *best, Peak next) {
    if (next.score > best->score ||
        (next.score == best->score && (next.y < best->y || (next.y == best->y && next.x < best->x))))
        *best = next;
}

bool matcher_verify(const Image *src, const Image *target, int x, int y, const Stats *stats,
                    double inv_n, double variance, bool flat, int64_t deadline, Peak *peak);

GpuContext *gpu_create(void);
void gpu_destroy(GpuContext *gpu);
int gpu_search_coarse(GpuContext *gpu, const Image *src, const Image *target,
                      int left, int top, int w, int h,
                      const Point *points, int count,
                      const Stats *full, double inv_n, double variance,
                      const Stats *sampled, double sample_inv, double sample_var,
                      bool flat, int64_t deadline, Peak *peak);

#endif
