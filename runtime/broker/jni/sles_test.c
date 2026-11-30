/* Test tool for sys.sh: OpenSL ES (libOpenSLES.so of the broker component) plays 990 Hz for 1 s through an Android
 * simple buffer queue player (PCM 16 bit mono 48 kHz), as NDK apps do. Prints "SLES ..." lines; exit 0 if played. */
#include <math.h>
#include <stdio.h>
#include <unistd.h>
#include <SLES/OpenSLES.h>
#include <SLES/OpenSLES_Android.h>

static short buf[2][4800]; static int queued, n_cb; static double ph;
static void fill(short *b) { for (int i = 0; i < 4800; i++) { b[i] = (short)(9000 * sin(ph)); ph += 2 * M_PI * 990 / 48000; } }
static void cb(SLAndroidSimpleBufferQueueItf q, void *u) {
    (void)u; n_cb++;
    if (queued < 10) { fill(buf[queued & 1]); (*q)->Enqueue(q, buf[queued & 1], sizeof buf[0]); queued++; }
}
#define CK(x) do { SLresult r_ = (x); if (r_ != SL_RESULT_SUCCESS) { printf("SLES %s failed: %u\n", #x, (unsigned)r_); return 1; } } while (0)
int main(void) {
    SLObjectItf eo, mix, po; SLEngineItf e; SLPlayItf play; SLAndroidSimpleBufferQueueItf q;
    CK(slCreateEngine(&eo, 0, NULL, 0, NULL, NULL)); CK((*eo)->Realize(eo, SL_BOOLEAN_FALSE));
    CK((*eo)->GetInterface(eo, SL_IID_ENGINE, &e));
    CK((*e)->CreateOutputMix(e, &mix, 0, NULL, NULL)); CK((*mix)->Realize(mix, SL_BOOLEAN_FALSE));
    SLDataLocator_AndroidSimpleBufferQueue loc = { SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, 2 };
    SLDataFormat_PCM pcm = { SL_DATAFORMAT_PCM, 1, SL_SAMPLINGRATE_48, SL_PCMSAMPLEFORMAT_FIXED_16, SL_PCMSAMPLEFORMAT_FIXED_16,
                             SL_SPEAKER_FRONT_CENTER, SL_BYTEORDER_LITTLEENDIAN };
    SLDataSource src = { &loc, &pcm };
    SLDataLocator_OutputMix out = { SL_DATALOCATOR_OUTPUTMIX, mix };
    SLDataSink snk = { &out, NULL };
    const SLInterfaceID ids[] = { SL_IID_ANDROIDSIMPLEBUFFERQUEUE }; const SLboolean req[] = { SL_BOOLEAN_TRUE };
    CK((*e)->CreateAudioPlayer(e, &po, &src, &snk, 1, ids, req)); CK((*po)->Realize(po, SL_BOOLEAN_FALSE));
    CK((*po)->GetInterface(po, SL_IID_PLAY, &play)); CK((*po)->GetInterface(po, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &q));
    CK((*q)->RegisterCallback(q, cb, NULL));
    for (int i = 0; i < 2; i++) { fill(buf[i]); CK((*q)->Enqueue(q, buf[i], sizeof buf[0])); queued++; }
    CK((*play)->SetPlayState(play, SL_PLAYSTATE_PLAYING));
    usleep(1300000);
    SLmillisecond pos = 0; (*play)->GetPosition(play, &pos);
    printf("SLES played buffers %d callbacks %d position %u ms\n", queued, n_cb, (unsigned)pos);
    (*play)->SetPlayState(play, SL_PLAYSTATE_STOPPED);
    (*po)->Destroy(po); (*mix)->Destroy(mix); (*eo)->Destroy(eo);
    return n_cb >= 9 ? 0 : 1;
}
