#include <string.h>
#include "ww_frontend.h"
#include "ww_detector.h"

static void frame(void *ctx, const int8_t *features) {
    int8_t **out = ctx;
    memcpy(*out, features, WW_MODEL_FEATURES);
    *out += WW_MODEL_FEATURES;
}

int features(const int16_t *pcm, size_t n, int8_t *out) {
    ww_frontend_t *f = ww_frontend_create();
    if (!f) return -1;
    int count = ww_frontend_push(f, pcm, n, frame, &out);
    ww_frontend_destroy(f);
    return count;
}

ww_runner_t *load(const uint8_t *data, size_t len) {
    ww_config_t cfg = {data, len, 16000, WW_SENSITIVITY_DEFAULT, WW_VAD_ENERGY};
    return ww_runner_create(&cfg);
}

static void score(void *ctx, float p) {
    float **out = ctx;
    *(*out)++ = p;
}

int scores(ww_runner_t *r, const int16_t *pcm, size_t n, float *out) {
    float *ptr = out;
    ww_runner_set_score_hook(r, score, &ptr);
    ww_runner_feed(r, pcm, n);
    ww_runner_set_score_hook(r, NULL, NULL);
    return ww_runner_ok(r) ? ptr - out : -1;
}

int wakes(const float *p, size_t n, float threshold) {
    ww_detector_t detector;
    ww_detector_init(&detector, WW_SENSITIVITY_DEFAULT);
    detector.cutoff = threshold;
    int count = 0;
    for (size_t i = 0; i < n; ++i) count += ww_detector_push(&detector, p[i]);
    return count;
}
