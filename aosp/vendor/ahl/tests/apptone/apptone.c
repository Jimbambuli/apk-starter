// ahl_apptone [SECONDS [HZ]]: a sine of HZ (440) at a fifth of full scale on both channels, SECONDS (5) long, written to an
// AAudio output stream (usage media, shared, no performance mode: AudioTrack in this process); prints the stream as it was
// opened, the frames written and the stream's underruns (AAudioStream_getXRunCount). Exit status 0 if all frames went out.
#include <aaudio/AAudio.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#define FRAMES 480u

int main(int argc, char** argv) {
    const uint32_t seconds = argc > 1 ? (uint32_t)strtoul(argv[1], NULL, 10) : 5u;
    const double hz = argc > 2 ? strtod(argv[2], NULL) : 440.0;
    AAudioStreamBuilder* builder = NULL;
    AAudioStream* stream = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&builder);
    if (r != AAUDIO_OK) { printf("apptone: createStreamBuilder %s\n", AAudio_convertResultToText(r)); return 1; }
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    r = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (r != AAUDIO_OK) { printf("apptone: openStream %s\n", AAudio_convertResultToText(r)); return 1; }
    const int32_t rate = AAudioStream_getSampleRate(stream);
    printf("apptone: open, %d Hz, %d channels, format %d, buffer %d frames, mmap %d\n", rate, AAudioStream_getChannelCount(stream),
           (int)AAudioStream_getFormat(stream), AAudioStream_getBufferSizeInFrames(stream), (int)AAudioStream_isMMapUsed(stream));
    r = AAudioStream_requestStart(stream);
    if (r != AAUDIO_OK) { printf("apptone: requestStart %s\n", AAudio_convertResultToText(r)); AAudioStream_close(stream); return 1; }
    int16_t buf[FRAMES * 2];
    const uint64_t total = (uint64_t)seconds * (uint64_t)rate;
    uint64_t written = 0;
    double phase = 0.0;
    const double step = 2.0 * M_PI * hz / (double)rate;
    while (written < total) {
        for (uint32_t i = 0; i < FRAMES; i++) {
            const int16_t v = (int16_t)(0.2 * 32767.0 * sin(phase));
            buf[2 * i] = v;
            buf[2 * i + 1] = v;
            phase += step;
            if (phase > 2.0 * M_PI) phase -= 2.0 * M_PI;
        }
        const aaudio_result_t n = AAudioStream_write(stream, buf, FRAMES, 1000000000LL);
        if (n < 0) { printf("apptone: write %s after %llu frames\n", AAudio_convertResultToText(n), (unsigned long long)written); break; }
        written += (uint64_t)n;
    }
    printf("apptone: %llu frames written, %d underruns\n", (unsigned long long)written, AAudioStream_getXRunCount(stream));
    AAudioStream_requestStop(stream);
    AAudioStream_close(stream);
    return written >= total ? 0 : 1;
}
