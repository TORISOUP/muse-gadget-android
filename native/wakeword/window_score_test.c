// Host test: link this file against the same upstream ww_detector.c as the JNI.
#include <assert.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include "window_score.h"
#include "resample24_to_16.h"
#include "resample48_to_16.h"

static void test_window_score(void) {
    const int trace[] = {0, 0, 0, 0, 0, 5, 18, 68, 32, 18, 4, 0};
    for (int level = 0; level <= 3; level++) {
        ww_detector_t d;
        ww_detector_init(&d, level == 3 ? WW_SENSITIVITY_HIGH : (ww_sensitivity_t)level);
        if (level == 3) d.cutoff = 0.10f;
        float peak = 0.0f;
        int hits = 0;
        for (unsigned i = 0; i < sizeof(trace) / sizeof(trace[0]); i++) {
            const float p = trace[i] / 256.f;
            const float mean = muse_window_score(&d, p);
            const bool fired = ww_detector_push(&d, p);
            assert(fired == (mean > d.cutoff));
            if (mean > peak) peak = mean;
            hits += fired;
        }
        assert(peak == 141.f / 1280 && hits == (level == 3));
        if (hits) assert(muse_window_score(&d, 1.f) == 0.f);
        const float cutoff = d.cutoff;
        ww_detector_reset(&d);
        assert(d.cutoff == cutoff);
        for (int i = 0; i < 4; ++i) {
            assert(muse_window_score(&d, 1.f) == 0.f);
            assert(!ww_detector_push(&d, 1.f));
        }
        assert(muse_window_score(&d, 1.f) == 1.f);
        assert(ww_detector_push(&d, 1.f));
    }
}

static int peak24_after_warmup(double hz) {
    enum { IN_N = 7200, OUT_MAX = 4805 };
    int16_t in[IN_N];
    int16_t out[OUT_MAX];
    for (int i = 0; i < IN_N; i++) {
        in[i] = (int16_t)lrint(12000.0 * sin(2.0 * M_PI * hz * (double)i / 24000.0));
    }
    muse_ww_resampler24_t *r = muse_ww_resampler24_create();
    assert(r != NULL);
    size_t n = muse_ww_resampler24_feed(r, in, IN_N, out);
    assert(n == (IN_N * 2) / 3);
    int peak = 0;
    for (size_t i = 300; i < n; i++) {
        int a = abs((int)out[i]);
        if (a > peak) peak = a;
    }
    muse_ww_resampler24_destroy(r);
    return peak;
}

static void test_resampler24(void) {
    enum { IN_N = 2400, OUT_N = 1600 };
    int16_t in[IN_N];
    int16_t ref[OUT_N];
    int16_t got[OUT_N];
    for (int i = 0; i < IN_N; i++) {
        double t = (double)i / 24000.0;
        in[i] = (int16_t)lrint(11000.0 * sin(2.0 * M_PI * (300.0 + 3500.0 * t) * t));
    }
    muse_ww_resampler24_t *r = muse_ww_resampler24_create();
    assert(r != NULL);
    assert(muse_ww_resampler24_feed(r, in, IN_N, ref) == OUT_N);

    const size_t steps[] = {1, 2, 3, 5, 7, 64, 960, 1919};
    for (size_t s = 0; s < sizeof(steps) / sizeof(steps[0]); s++) {
        muse_ww_resampler24_reset(r);
        size_t step = steps[s];
        size_t total = 0;
        for (size_t off = 0; off < IN_N; off += step) {
            size_t chunk = IN_N - off < step ? IN_N - off : step;
            total += muse_ww_resampler24_feed(r, in + off, chunk, got + total);
        }
        assert(total == OUT_N);
        assert(memcmp(ref, got, sizeof(ref)) == 0);
    }
    muse_ww_resampler24_destroy(r);

    /* Full 125-7,500 Hz microfrontend speech/sibilant band passes cleanly; >= 8 kHz is suppressed. */
    assert(peak24_after_warmup(300.0) > 11850);
    assert(peak24_after_warmup(1000.0) > 11850);
    assert(peak24_after_warmup(6000.0) > 11800);
    assert(peak24_after_warmup(7000.0) > 11700);
    assert(peak24_after_warmup(7350.0) > 11200);
    assert(peak24_after_warmup(7500.0) > 9800);
    assert(peak24_after_warmup(8200.0) < 120);
    assert(peak24_after_warmup(9500.0) < 60);
    assert(peak24_after_warmup(11000.0) < 40);
}

static int peak_after_warmup(double hz) {
    enum { IN_N = 9600, OUT_MAX = 3205 };
    int16_t in[IN_N];
    int16_t out[OUT_MAX];
    for (int i = 0; i < IN_N; i++) {
        in[i] = (int16_t)lrint(12000.0 * sin(2.0 * M_PI * hz * (double)i / 48000.0));
    }
    muse_ww_resampler48_t *r = muse_ww_resampler48_create();
    assert(r != NULL);
    size_t n = muse_ww_resampler48_feed(r, in, IN_N, out);
    assert(n == IN_N / 3);
    int peak = 0;
    for (size_t i = 300; i < n; i++) {
        int a = abs((int)out[i]);
        if (a > peak) peak = a;
    }
    muse_ww_resampler48_destroy(r);
    return peak;
}

static void test_resampler48(void) {
    enum { IN_N = 4800, OUT_N = 1600 };
    int16_t in[IN_N];
    int16_t ref[OUT_N];
    int16_t got[OUT_N];
    for (int i = 0; i < IN_N; i++) {
        double t = (double)i / 48000.0;
        in[i] = (int16_t)lrint(11000.0 * sin(2.0 * M_PI * (300.0 + 4000.0 * t) * t));
    }
    muse_ww_resampler48_t *r = muse_ww_resampler48_create();
    assert(r != NULL);
    assert(muse_ww_resampler48_feed(r, in, IN_N, ref) == OUT_N);

    const size_t steps[] = {1, 2, 3, 5, 7, 64, 960, 1919};
    for (size_t s = 0; s < sizeof(steps) / sizeof(steps[0]); s++) {
        muse_ww_resampler48_reset(r);
        size_t step = steps[s];
        size_t total = 0;
        for (size_t off = 0; off < IN_N; off += step) {
            size_t chunk = IN_N - off < step ? IN_N - off : step;
            total += muse_ww_resampler48_feed(r, in + off, chunk, got + total);
        }
        assert(total == OUT_N);
        assert(memcmp(ref, got, sizeof(ref)) == 0);
    }
    muse_ww_resampler48_destroy(r);

    /* Speech & sibilant band up to 7.5 kHz passes cleanly; stopband (> 8 kHz) does not alias back. */
    assert(peak_after_warmup(300.0) > 11850);
    assert(peak_after_warmup(1000.0) > 11850);
    assert(peak_after_warmup(3000.0) > 11800);
    assert(peak_after_warmup(6000.0) > 11800);
    assert(peak_after_warmup(7000.0) > 11700);
    assert(peak_after_warmup(7350.0) > 11200);
    assert(peak_after_warmup(7500.0) > 9800);
    assert(peak_after_warmup(8200.0) < 120);
    assert(peak_after_warmup(9500.0) < 60);
    assert(peak_after_warmup(15000.0) < 40);
    assert(peak_after_warmup(21000.0) < 40);
}

int main(void) {
    test_window_score();
    test_resampler24();
    test_resampler48();
    return 0;
}
