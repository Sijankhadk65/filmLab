/*
 * Silver-halide grain renderer (Boolean / Poisson disk model).
 *
 * Each emulsion layer is a sea of developed grains. Grain centres are a Poisson
 * process whose local intensity lambda(x) is set so that the expected optical
 * density equals the density from the characteristic curve:
 *     E[transmittance] = exp(-lambda * pi * E[r^2]) = 10^-D
 *     lambda = D * ln(10) / (pi * E[r^2])                (Nutting's law)
 * Grain radii are log-normal. The plane is cut into cells; each cell's grains
 * come from a hash of its coordinates, so every grain in the frame exists
 * deterministically (billions of them) without being stored anywhere.
 * Each pixel rasterises the grains that touch it into an 8x8 sub-pixel mask;
 * the covered fraction gives the pixel's transmittance.
 *
 * This file is a line-for-line twin of app/src/main/assets/shaders/grain.comp.
 * Build: gcc -O3 -march=native -ffast-math -fopenmp -shared -fPIC grain.c -o libgrain.so
 */
#include <stdint.h>
#include <math.h>

#define SMALL_R 0.1875f  /* 1.5 sub-pixels */

static inline uint32_t pcg(uint32_t v) {
    uint32_t s = v * 747796405u + 2891336453u;
    uint32_t w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u;
    return (w >> 22u) ^ w;
}
static inline float u01(uint32_t *st) { *st = pcg(*st); return (float)(*st >> 8) * (1.0f / 16777216.0f); }
static inline uint32_t cell_seed(int cx, int cy, uint32_t ls) {
    return pcg(((uint32_t)cx * 0x8da6b343u) ^ pcg(((uint32_t)cy * 0xd8163841u) ^ ls));
}
static inline int poisson(float m, uint32_t *st) {
    float L = expf(-m), p = 1.0f; int k = 0;
    do { k++; p *= u01(st); } while (p > L && k < 64);
    return k - 1;
}

/* Derived parameters, identical to FilmStock.kt */
void grain_params(float mu, float spread, float *mlog, float *slog, float *rmax, float *lamScale) {
    float s2 = logf(1.0f + spread * spread);
    *slog = sqrtf(s2);
    *mlog = logf(mu) - 0.5f * s2;
    *rmax = expf(*mlog + 3.0f * *slog);
    float Er2 = mu * mu * (1.0f + spread * spread);
    *lamScale = 2.302585093f / (3.14159265f * Er2);
}

/* D: density map (w*h, row-major) for one layer. T_out: transmittance per pixel. */
double grain_layer(const float *D, int w, int h, float *T_out, float mu, float spread, uint32_t seed) {
    float mlog, slog, rmax, lamScale;
    grain_params(mu, spread, &mlog, &slog, &rmax, &lamScale);
    const float delta = rmax;
    double grains = 0;
    #pragma omp parallel for schedule(dynamic, 4) reduction(+:grains)
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            uint32_t m0 = 0, m1 = 0;
            float small = 0.0f;
            int cx0 = (int)floorf(((float)x - rmax) / delta), cx1 = (int)floorf(((float)x + 1.0f + rmax) / delta);
            int cy0 = (int)floorf(((float)y - rmax) / delta), cy1 = (int)floorf(((float)y + 1.0f + rmax) / delta);
            for (int cy = cy0; cy <= cy1; cy++) {
                int py = (int)(((float)cy + 0.5f) * delta); py = py < 0 ? 0 : (py >= h ? h - 1 : py);
                for (int cx = cx0; cx <= cx1; cx++) {
                    int px = (int)(((float)cx + 0.5f) * delta); px = px < 0 ? 0 : (px >= w ? w - 1 : px);
                    float mean = D[py * w + px] * lamScale * delta * delta;
                    if (mean <= 1e-4f) continue;
                    uint32_t st = cell_seed(cx, cy, seed);
                    int n = poisson(mean, &st);
                    grains += n;
                    for (int i = 0; i < n; i++) {
                        float gx = ((float)cx + u01(&st)) * delta - (float)x;
                        float gy = ((float)cy + u01(&st)) * delta - (float)y;
                        float nrm = (u01(&st) + u01(&st) + u01(&st) - 1.5f) * 2.0f;
                        float r = expf(mlog + slog * nrm);
                        if (gx + r < 0.0f || gx - r > 1.0f || gy + r < 0.0f || gy - r > 1.0f) continue;
                        if (r < SMALL_R) {
                            /* grain smaller than the sub-pixel grid: add its clipped area
                               (Poisson mean-field), so tiny grains don't alias */
                            float ox = fminf(gx + r, 1.0f) - fmaxf(gx - r, 0.0f);
                            float oy = fminf(gy + r, 1.0f) - fmaxf(gy - r, 0.0f);
                            small += 0.785398163f * ox * oy;   /* pi r^2 * (ox*oy)/(2r)^2 */
                            continue;
                        }
                        int j0 = (int)ceilf((gy - r) * 8.0f - 0.5f); if (j0 < 0) j0 = 0;
                        int j1 = (int)floorf((gy + r) * 8.0f - 0.5f); if (j1 > 7) j1 = 7;
                        for (int j = j0; j <= j1; j++) {
                            float dy = ((float)j + 0.5f) * 0.125f - gy;
                            float hw2 = r * r - dy * dy;
                            if (hw2 < 0.0f) continue;
                            float hw = sqrtf(hw2);
                            int i0 = (int)ceilf((gx - hw) * 8.0f - 0.5f); if (i0 < 0) i0 = 0;
                            int i1 = (int)floorf((gx + hw) * 8.0f - 0.5f); if (i1 > 7) i1 = 7;
                            if (i0 > i1) continue;
                            uint32_t bits = ((1u << (i1 - i0 + 1)) - 1u) << i0;
                            if (j < 4) m0 |= bits << ((j & 3) * 8); else m1 |= bits << ((j & 3) * 8);
                        }
                    }
                }
            }
            float cov = (float)(__builtin_popcount(m0) + __builtin_popcount(m1)) / 64.0f;
            T_out[y * w + x] = (1.0f - cov) * expf(-small);
        }
    }
    return grains;
}
