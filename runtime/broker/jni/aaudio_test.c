/* Test tool for sys.sh: libaaudio.so (dlopen, as NDK users such as Oboe do) plays 550 Hz through the data callback,
 * then 770 Hz with blocking writes, 1 s each, float stereo 48 kHz. Prints "AAUDIO ..." lines; exit 0 if both played. */
#include <dlfcn.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>
#define __INTRODUCED_IN(api_level)
#define _Nonnull
#define _Nullable
#define _Null_unspecified
#include "aaudio/AAudio.h"

#define F(name) typeof(&name) p_##name = (typeof(&name))dlsym(h, #name)
static double phase; static int64_t frames_cb;
static aaudio_data_callback_result_t cb(AAudioStream *s, void *u, void *data, int32_t n) {
    float *o = data;
    for (int i = 0; i < n; i++) { float v = 0.3f * sin(phase); phase += 2 * M_PI * 550 / 48000; o[2 * i] = o[2 * i + 1] = v; }
    frames_cb += n;
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}
int main(int argc, char **argv) {
    void *h = dlopen(argc > 1 ? argv[1] : "libaaudio.so", RTLD_NOW);
    if (!h) { printf("AAUDIO dlopen failed: %s\n", dlerror()); return 1; }
    F(AAudio_createStreamBuilder); F(AAudioStreamBuilder_setFormat); F(AAudioStreamBuilder_setChannelCount); F(AAudioStreamBuilder_setSampleRate);
    F(AAudioStreamBuilder_setDataCallback); F(AAudioStreamBuilder_openStream); F(AAudioStreamBuilder_delete); F(AAudioStream_requestStart);
    F(AAudioStream_requestStop); F(AAudioStream_close); F(AAudioStream_write); F(AAudioStream_getFramesRead); F(AAudioStream_getFramesPerBurst);
    F(AAudioStream_getBufferCapacityInFrames); F(AAudioStream_getState); F(AAudio_convertResultToText);
    int rc = 0;
    for (int mode = 0; mode < 2; mode++) {
        AAudioStreamBuilder *b; AAudioStream *s;
        p_AAudio_createStreamBuilder(&b);
        p_AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT); p_AAudioStreamBuilder_setChannelCount(b, 2); p_AAudioStreamBuilder_setSampleRate(b, 48000);
        if (mode == 0) p_AAudioStreamBuilder_setDataCallback(b, cb, NULL);
        aaudio_result_t r = p_AAudioStreamBuilder_openStream(b, &s);
        p_AAudioStreamBuilder_delete(b);
        if (r != AAUDIO_OK) { printf("AAUDIO open failed: %s\n", p_AAudio_convertResultToText(r)); return 1; }
        printf("AAUDIO %s burst %d capacity %d\n", mode ? "write" : "callback", p_AAudioStream_getFramesPerBurst(s), p_AAudioStream_getBufferCapacityInFrames(s));
        p_AAudioStream_requestStart(s);
        if (mode == 0) usleep(1000000);
        else {
            float buf[2 * 480]; double ph = 0; int64_t total = 0;
            for (int k = 0; k < 100; k++) {
                for (int i = 0; i < 480; i++) { float v = 0.3f * sin(ph); ph += 2 * M_PI * 770 / 48000; buf[2 * i] = buf[2 * i + 1] = v; }
                aaudio_result_t w = p_AAudioStream_write(s, buf, 480, 1000000000LL);
                if (w != 480) { printf("AAUDIO write returned %d\n", w); rc = 1; break; }
                total += w;
            }
            printf("AAUDIO write frames %lld\n", (long long)total);
        }
        p_AAudioStream_requestStop(s);
        printf("AAUDIO %s state %d frames read %lld%s\n", mode ? "write" : "callback", p_AAudioStream_getState(s),
               (long long)p_AAudioStream_getFramesRead(s), mode ? "" : "");
        if (mode == 0) { printf("AAUDIO callback frames %lld\n", (long long)frames_cb); if (frames_cb < 40000) rc = 1; }
        p_AAudioStream_close(s);
    }
    return rc;
}
