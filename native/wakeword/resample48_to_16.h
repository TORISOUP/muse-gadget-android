#pragma once

/*
 * Streaming 48 to 16 kHz (3:1) FIR decimator for the wake-word tap:
 * 381-tap (3.96 ms) Hann-windowed sinc low-pass at 7.68 kHz, matching
 * resample24_to_16.h so sibilants up to the 7.5 kHz microfrontend band edge
 * pass cleanly while >= 8.0 kHz energy is attenuated below -44 dB.
 * Chunk-boundary independent.
 */

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define WW_RESAMPLE48_TAPS 381
#define WW_RESAMPLE48_RING 512
#define WW_RESAMPLE48_MASK (WW_RESAMPLE48_RING - 1)

typedef struct muse_ww_resampler48 {
    double taps[WW_RESAMPLE48_TAPS];
    double history[WW_RESAMPLE48_RING * 2]; /* mirrored ring; newest at history[head] */
    int head;
    int phase;
} muse_ww_resampler48_t;

static inline void muse_ww_resampler48_reset(muse_ww_resampler48_t *r) {
    if (r == NULL) return;
    memset(r->history, 0, sizeof(r->history));
    r->head = 0;
    r->phase = 0;
}

static inline int16_t muse_ww_r48_round_clamp(double acc) {
    if (acc >= 32767.0) return 32767;
    if (acc <= -32768.0) return -32768;
#if defined(__aarch64__)
    return (int16_t)(int)__builtin_rint(acc);
#else
    /* Exact IEEE-754 round-to-nearest-even without a libc nearbyint call. */
    const double magic = 4503599627370496.0; /* 2^52 */
    const double v = acc >= 0.0 ? (acc + magic) - magic : (acc - magic) + magic;
    return (int16_t)(int)v;
#endif
}

static inline muse_ww_resampler48_t *muse_ww_resampler48_create(void) {
    muse_ww_resampler48_t *r = (muse_ww_resampler48_t *)calloc(1, sizeof(*r));
    if (r == NULL) return NULL;
    const int center = (WW_RESAMPLE48_TAPS - 1) / 2;
    const double fc_norm = 7680.0 / 24000.0; /* 0.32 of 24 kHz Nyquist */
    double total = 0.0;
    for (int k = 0; k < WW_RESAMPLE48_TAPS; k++) {
        const double offset = (double)(k - center);
        const double sinc = offset == 0.0 ? fc_norm : sin(M_PI * fc_norm * offset) / (M_PI * offset);
        const double win = 0.5 - 0.5 * cos(2.0 * M_PI * (double)k / (double)(WW_RESAMPLE48_TAPS - 1));
        r->taps[k] = sinc * win;
        total += r->taps[k];
    }
    for (int k = 0; k < WW_RESAMPLE48_TAPS; k++) {
        r->taps[k] /= total;
    }
    muse_ww_resampler48_reset(r);
    return r;
}

static inline void muse_ww_resampler48_destroy(muse_ww_resampler48_t *r) {
    free(r);
}

/* Writes at most (n + 2) / 3 samples to out; returns how many. */
static inline size_t muse_ww_resampler48_feed(
    muse_ww_resampler48_t *r,
    const int16_t *in,
    size_t n,
    int16_t *out
) {
    size_t written = 0;
    size_t i = 0;
    int head = r->head;
    int phase = r->phase;
    double *const hist = r->history;
    const double *const taps = r->taps;

    while (i < n && phase != 0) {
        head = (head - 1) & WW_RESAMPLE48_MASK;
        const double s = (double)in[i++];
        hist[head] = s;
        hist[head + WW_RESAMPLE48_RING] = s;
        phase = (phase == 2) ? 0 : 2;
    }

    /* 12-in -> 4-out batched loop: shares tap loads 4x and runs 4 independent FMA chains in exact order. */
    while (i + 12 <= n) {
        const int h0 = (head - 1) & WW_RESAMPLE48_MASK;
        const int h1 = (head - 4) & WW_RESAMPLE48_MASK;
        const int h2 = (head - 7) & WW_RESAMPLE48_MASK;
        const int h3 = (head - 10) & WW_RESAMPLE48_MASK;
        for (int s = 0; s < 12; s++) {
            head = (head - 1) & WW_RESAMPLE48_MASK;
            const double v = (double)in[i++];
            hist[head] = v;
            hist[head + WW_RESAMPLE48_RING] = v;
        }
        const double *const p0 = hist + h0;
        const double *const p1 = hist + h1;
        const double *const p2 = hist + h2;
        const double *const p3 = hist + h3;
        double acc0 = 0.0, acc1 = 0.0, acc2 = 0.0, acc3 = 0.0;
        /* taps[0] and taps[380] are exact 0.0 (Hann endpoints); summing 1..379 is bit-identical. */
        for (int k = 1; k < WW_RESAMPLE48_TAPS - 1; k++) {
            const double c = taps[k];
            acc0 += p0[k] * c;
            acc1 += p1[k] * c;
            acc2 += p2[k] * c;
            acc3 += p3[k] * c;
        }
        out[written] = muse_ww_r48_round_clamp(acc0);
        out[written + 1] = muse_ww_r48_round_clamp(acc1);
        out[written + 2] = muse_ww_r48_round_clamp(acc2);
        out[written + 3] = muse_ww_r48_round_clamp(acc3);
        written += 4;
    }

    while (i < n) {
        head = (head - 1) & WW_RESAMPLE48_MASK;
        const double s = (double)in[i++];
        hist[head] = s;
        hist[head + WW_RESAMPLE48_RING] = s;
        if (phase == 0) {
            const double *const h = hist + head;
            double acc = 0.0;
            for (int k = 0; k < WW_RESAMPLE48_TAPS; k++) acc += h[k] * taps[k];
            out[written++] = muse_ww_r48_round_clamp(acc);
            phase = 1;
        } else {
            phase = (phase == 1) ? 2 : 0;
        }
    }

    r->head = head;
    r->phase = phase;
    return written;
}
