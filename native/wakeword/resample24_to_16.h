#pragma once

/*
 * Streaming 24 to 16 kHz (2:3) polyphase FIR resampler for the wake-word tap:
 * 191-tap (3.96 ms) two-phase Hann-windowed sinc low-pass at 7.68 kHz.
 * Preserves high-frequency speech sibilants (/h/, /s/, /z/) across the full
 * 125-7,500 Hz microfrontend filterbank (~86% amplitude at 7.5 kHz vs ~26%
 * with a 63-tap 7.2 kHz filter) while suppressing >= 8.0 kHz aliasing below
 * -44 dB. Both polyphase branches center their window symmetrically on the
 * fractional sample offset, and output is independent of input chunk boundaries.
 */

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define WW_RESAMPLE24_TAPS 191
#define WW_RESAMPLE24_RING 256
#define WW_RESAMPLE24_MASK (WW_RESAMPLE24_RING - 1)

typedef struct muse_ww_resampler24 {
    double taps[2][WW_RESAMPLE24_TAPS];
    double history[WW_RESAMPLE24_RING * 2]; /* mirrored ring; newest at history[head] */
    int head;
    int phase; /* 0: emit phase 0, 1: emit phase 1, 2: skip */
} muse_ww_resampler24_t;

static inline void muse_ww_resampler24_reset(muse_ww_resampler24_t *r) {
    if (r == NULL) return;
    memset(r->history, 0, sizeof(r->history));
    r->head = 0;
    r->phase = 0;
}

static inline int16_t muse_ww_r24_round_clamp(double acc) {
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

static inline muse_ww_resampler24_t *muse_ww_resampler24_create(void) {
    muse_ww_resampler24_t *r = (muse_ww_resampler24_t *)calloc(1, sizeof(*r));
    if (r == NULL) return NULL;
    const int center = (WW_RESAMPLE24_TAPS - 1) / 2;
    const double span = (double)(WW_RESAMPLE24_TAPS - 1);
    const double fc_norm = 7680.0 / 12000.0; /* 0.64 of 12 kHz Nyquist */
    for (int phase = 0; phase < 2; phase++) {
        double total = 0.0;
        for (int k = 0; k < WW_RESAMPLE24_TAPS; k++) {
            const double u = (double)k + 0.5 * (double)phase;
            if (u > span) {
                r->taps[phase][k] = 0.0;
                continue;
            }
            const double offset = u - (double)center;
            const double sinc = offset == 0.0
                ? fc_norm
                : sin(M_PI * fc_norm * offset) / (M_PI * offset);
            const double win = 0.5 - 0.5 * cos(2.0 * M_PI * u / span);
            r->taps[phase][k] = sinc * win;
            total += r->taps[phase][k];
        }
        for (int k = 0; k < WW_RESAMPLE24_TAPS; k++) {
            r->taps[phase][k] /= total;
        }
    }
    muse_ww_resampler24_reset(r);
    return r;
}

static inline void muse_ww_resampler24_destroy(muse_ww_resampler24_t *r) {
    free(r);
}

/* Writes at most n * 2 / 3 + 1 samples to out; returns how many. */
static inline size_t muse_ww_resampler24_feed(
    muse_ww_resampler24_t *r,
    const int16_t *in,
    size_t n,
    int16_t *out
) {
    size_t written = 0;
    size_t i = 0;
    int head = r->head;
    int phase = r->phase;
    double *const hist = r->history;
    const double *const t0 = r->taps[0];
    const double *const t1 = r->taps[1];

    /* Align to phase == 0 before entering the 6-in -> 4-out batched steady-state loop. */
    while (i < n && phase != 0) {
        head = (head - 1) & WW_RESAMPLE24_MASK;
        const double s = (double)in[i++];
        hist[head] = s;
        hist[head + WW_RESAMPLE24_RING] = s;
        if (phase == 1) {
            const double *const h = hist + head;
            double acc = 0.0;
            for (int k = 0; k < WW_RESAMPLE24_TAPS; k++) acc += h[k] * t1[k];
            out[written++] = muse_ww_r24_round_clamp(acc);
            phase = 2;
        } else {
            phase = 0;
        }
    }

    /* 6-in -> 4-out batched loop: shares tap loads and runs 4 independent FMA chains in exact order. */
    while (i + 6 <= n) {
        const int h0 = (head - 1) & WW_RESAMPLE24_MASK;
        const int h1 = (head - 2) & WW_RESAMPLE24_MASK;
        const int h2 = (head - 4) & WW_RESAMPLE24_MASK;
        const int h3 = (head - 5) & WW_RESAMPLE24_MASK;
        for (int s = 0; s < 6; s++) {
            head = (head - 1) & WW_RESAMPLE24_MASK;
            const double v = (double)in[i++];
            hist[head] = v;
            hist[head + WW_RESAMPLE24_RING] = v;
        }
        const double *const p0 = hist + h0;
        const double *const p1 = hist + h1;
        const double *const p2 = hist + h2;
        const double *const p3 = hist + h3;
        double acc0 = 0.0, acc1 = 0.0, acc2 = 0.0, acc3 = 0.0;
        for (int k = 0; k < WW_RESAMPLE24_TAPS; k++) {
            const double c0 = t0[k];
            const double c1 = t1[k];
            acc0 += p0[k] * c0;
            acc1 += p1[k] * c1;
            acc2 += p2[k] * c0;
            acc3 += p3[k] * c1;
        }
        out[written] = muse_ww_r24_round_clamp(acc0);
        out[written + 1] = muse_ww_r24_round_clamp(acc1);
        out[written + 2] = muse_ww_r24_round_clamp(acc2);
        out[written + 3] = muse_ww_r24_round_clamp(acc3);
        written += 4;
    }

    while (i < n) {
        head = (head - 1) & WW_RESAMPLE24_MASK;
        const double s = (double)in[i++];
        hist[head] = s;
        hist[head + WW_RESAMPLE24_RING] = s;
        if (phase != 2) {
            const double *const taps = r->taps[phase];
            const double *const h = hist + head;
            double acc = 0.0;
            for (int k = 0; k < WW_RESAMPLE24_TAPS; k++) acc += h[k] * taps[k];
            out[written++] = muse_ww_r24_round_clamp(acc);
            phase++;
        } else {
            phase = 0;
        }
    }

    r->head = head;
    r->phase = phase;
    return written;
}
