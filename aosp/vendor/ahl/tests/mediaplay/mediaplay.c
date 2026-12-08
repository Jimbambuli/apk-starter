// ahl_mediaplay FILE OUTDIR [VIDEO_CODEC|- [p010]]: decodes the first video and the first audio track of FILE with the NDK's
// media API, as an app does: AMediaExtractor for the samples, an AMediaCodec decoder by MIME type (the video one by name if
// VIDEO_CODEC is given and not -) in ByteBuffer mode (no surface); with p010 the video decoder is asked for
// COLOR_FormatYUVP010. The video frames go to OUTDIR/video.i420 (planes without padding, for a comparison with a reference
// decoder; P010 as 16-bit little-endian samples of 10 bit, as ffmpeg's yuv420p10le), the decoded sound
// to OUTDIR/audio.s16 (interleaved 16-bit PCM as the decoder gives it) and is played through an AAudio output stream
// (usage media). Prints per track the codec's name, the format and what was decoded, and
// for the sound the frames written and the stream's underruns. Exit status 0 if both tracks were decoded and played.
#include <aaudio/AAudio.h>
#include <fcntl.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

static int64_t now_us(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000 + t.tv_nsec / 1000;
}

static int32_t get_i32(AMediaFormat* f, const char* key, int32_t orElse) {
    int32_t v = 0;
    return AMediaFormat_getInt32(f, key, &v) ? v : orElse;
}

struct pcm {
    int16_t* data;
    size_t frames;
    size_t capacity;   // in frames
    int32_t rate, channels;
};

// one I420 frame from a decoder's YUV420 output buffer (planar or semi-planar by the color format, with stride and
// slice height of the output format), written without padding
static void write_i420(FILE* out, const uint8_t* b, AMediaFormat* f) {
    const int32_t w = get_i32(f, AMEDIAFORMAT_KEY_WIDTH, 0), h = get_i32(f, AMEDIAFORMAT_KEY_HEIGHT, 0);
    const int32_t stride = get_i32(f, AMEDIAFORMAT_KEY_STRIDE, w), slice = get_i32(f, AMEDIAFORMAT_KEY_SLICE_HEIGHT, h);
    const int32_t color = get_i32(f, AMEDIAFORMAT_KEY_COLOR_FORMAT, 19);
    if (color == 54) {   // COLOR_FormatYUVP010: 16-bit samples, the 10 bits at the top; stride and slice height in bytes, rows
        for (int32_t y = 0; y < h; y++) {
            const uint16_t* row = (const uint16_t*)(b + (size_t)y * (size_t)stride);
            for (int32_t x = 0; x < w; x++) { const uint16_t v = row[x] >> 6; fwrite(&v, 2, 1, out); }
        }
        const uint8_t* uv = b + (size_t)stride * (size_t)slice;
        for (uint32_t plane = 0; plane < 2u; plane++)
            for (int32_t y = 0; y < h / 2; y++) {
                const uint16_t* row = (const uint16_t*)(uv + (size_t)y * (size_t)stride);
                for (int32_t x = 0; x < w / 2; x++) { const uint16_t v = row[2 * x + (int32_t)plane] >> 6; fwrite(&v, 2, 1, out); }
            }
        return;
    }
    for (int32_t y = 0; y < h; y++) fwrite(b + (size_t)y * (size_t)stride, 1, (size_t)w, out);
    const uint8_t* c = b + (size_t)stride * (size_t)slice;
    if (color == 21) {   // COLOR_FormatYUV420SemiPlanar: interleaved UV
        for (uint32_t plane = 0; plane < 2u; plane++)
            for (int32_t y = 0; y < h / 2; y++)
                for (int32_t x = 0; x < w / 2; x++) fputc(c[(size_t)y * (size_t)stride + 2u * (size_t)x + plane], out);
    } else {             // planar (COLOR_FormatYUV420Planar, Flexible as Codec2's software decoders give it)
        for (uint32_t plane = 0; plane < 2u; plane++) {
            const uint8_t* p = c + (size_t)plane * (size_t)(stride / 2) * (size_t)(slice / 2);
            for (int32_t y = 0; y < h / 2; y++) fwrite(p + (size_t)y * (size_t)(stride / 2), 1, (size_t)(w / 2), out);
        }
    }
}

static const char* video_codec;   // VIDEO_CODEC, or NULL
static int32_t p010;              // ask the video decoder for COLOR_FormatYUVP010

// decodes track `track` of fd; video frames to `video` (may be NULL), sound to `pcm` (may be NULL); returns the frames decoded
static int64_t decode(int fd, off64_t size, size_t track, FILE* video, struct pcm* pcm) {
    AMediaExtractor* ex = AMediaExtractor_new();
    if (AMediaExtractor_setDataSourceFd(ex, fd, 0, size) != AMEDIA_OK) { printf("mediaplay: setDataSourceFd failed\n"); return -1; }
    AMediaFormat* in = AMediaExtractor_getTrackFormat(ex, track);
    const char* mime = NULL;
    AMediaFormat_getString(in, AMEDIAFORMAT_KEY_MIME, &mime);
    AMediaExtractor_selectTrack(ex, track);
    AMediaCodec* codec = video != NULL && video_codec != NULL ? AMediaCodec_createCodecByName(video_codec)
                                                              : AMediaCodec_createDecoderByType(mime);
    if (codec == NULL) { printf("mediaplay: no decoder for %s\n", mime); return -1; }
    char* name = NULL;
    AMediaCodec_getName(codec, &name);
    if (video != NULL && p010) AMediaFormat_setInt32(in, AMEDIAFORMAT_KEY_COLOR_FORMAT, 54);
    if (AMediaCodec_configure(codec, in, NULL, NULL, 0) != AMEDIA_OK || AMediaCodec_start(codec) != AMEDIA_OK) {
        printf("mediaplay: %s: configure/start failed\n", name);
        return -1;
    }
    const int64_t t0 = now_us();
    int64_t frames = 0, first_us = -1;
    uint32_t input_done = 0, output_done = 0;
    AMediaFormat* out = AMediaCodec_getOutputFormat(codec);
    while (!output_done && now_us() - t0 < 30000000) {
        if (!input_done) {
            const ssize_t i = AMediaCodec_dequeueInputBuffer(codec, 10000);
            if (i < AMEDIACODEC_INFO_TRY_AGAIN_LATER) { printf("mediaplay: %s: dequeueInputBuffer error %zd\n", name, i); break; }
            if (i >= 0) {
                size_t cap = 0;
                uint8_t* b = AMediaCodec_getInputBuffer(codec, (size_t)i, &cap);
                const ssize_t n = AMediaExtractor_readSampleData(ex, b, cap);
                if (n < 0) {
                    AMediaCodec_queueInputBuffer(codec, (size_t)i, 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                    input_done = 1;
                } else {
                    AMediaCodec_queueInputBuffer(codec, (size_t)i, 0, (size_t)n, AMediaExtractor_getSampleTime(ex), 0);
                    AMediaExtractor_advance(ex);
                }
            }
        }
        AMediaCodecBufferInfo info;
        const ssize_t o = AMediaCodec_dequeueOutputBuffer(codec, &info, 10000);
        if (o < AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) { printf("mediaplay: %s: dequeueOutputBuffer error %zd\n", name, o); break; }
        if (o == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat_delete(out);
            out = AMediaCodec_getOutputFormat(codec);
            printf("mediaplay: %s output format %s\n", name, AMediaFormat_toString(out));
        } else if (o >= 0) {
            size_t cap = 0;
            uint8_t* b = AMediaCodec_getOutputBuffer(codec, (size_t)o, &cap);
            if (info.size > 0) {
                if (first_us < 0) first_us = now_us() - t0;
                if (video != NULL) {
                    write_i420(video, b + info.offset, out);
                    frames++;
                } else if (pcm != NULL) {
                    pcm->rate = get_i32(out, AMEDIAFORMAT_KEY_SAMPLE_RATE, 0);
                    pcm->channels = get_i32(out, AMEDIAFORMAT_KEY_CHANNEL_COUNT, 0);
                    const size_t n = (size_t)info.size / sizeof(int16_t) / (size_t)pcm->channels;
                    if (pcm->frames + n > pcm->capacity) {
                        pcm->capacity = (pcm->frames + n) * 2u;
                        pcm->data = realloc(pcm->data, pcm->capacity * (size_t)pcm->channels * sizeof(int16_t));
                    }
                    memcpy(pcm->data + pcm->frames * (size_t)pcm->channels, b + info.offset, n * (size_t)pcm->channels * sizeof(int16_t));
                    pcm->frames += n;
                    frames += (int64_t)n;
                }
            }
            AMediaCodec_releaseOutputBuffer(codec, (size_t)o, false);
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) output_done = 1;
        }
    }
    printf("mediaplay: %s %s: %lld %s in %lld ms (first after %lld ms)%s\n", name, mime, (long long)frames,
           video != NULL ? "frames" : "audio frames", (long long)((now_us() - t0) / 1000), (long long)(first_us / 1000),
           output_done ? "" : ", no end of stream");
    AMediaCodec_stop(codec);
    AMediaCodec_releaseName(codec, name);
    AMediaCodec_delete(codec);
    AMediaFormat_delete(out);
    AMediaFormat_delete(in);
    AMediaExtractor_delete(ex);
    return output_done ? frames : -1;
}

static int32_t play(const struct pcm* pcm) {
    AAudioStreamBuilder* builder = NULL;
    AAudioStream* stream = NULL;
    AAudio_createStreamBuilder(&builder);
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, pcm->channels);
    AAudioStreamBuilder_setSampleRate(builder, pcm->rate);
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    aaudio_result_t r = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (r != AAUDIO_OK) { printf("mediaplay: openStream %s\n", AAudio_convertResultToText(r)); return 1; }
    printf("mediaplay: playing, %d Hz, %d channels\n", AAudioStream_getSampleRate(stream), AAudioStream_getChannelCount(stream));
    AAudioStream_requestStart(stream);
    size_t written = 0;
    while (written < pcm->frames) {
        const int32_t chunk = pcm->frames - written > 480u ? 480 : (int32_t)(pcm->frames - written);
        const aaudio_result_t n = AAudioStream_write(stream, pcm->data + written * (size_t)pcm->channels, chunk, 1000000000LL);
        if (n < 0) { printf("mediaplay: write %s\n", AAudio_convertResultToText(n)); break; }
        written += (size_t)n;
    }
    printf("mediaplay: %zu frames played, %d underruns\n", written, AAudioStream_getXRunCount(stream));
    AAudioStream_requestStop(stream);
    AAudioStream_close(stream);
    return written == pcm->frames ? 0 : 1;
}

int main(int argc, char** argv) {
    if (argc < 3) { fprintf(stderr, "usage: ahl_mediaplay FILE OUTDIR [VIDEO_CODEC|- [p010]]\n"); return 2; }
    video_codec = argc > 3 && strcmp(argv[3], "-") != 0 ? argv[3] : NULL;
    p010 = argc > 4 && strcmp(argv[4], "p010") == 0;
    const int32_t fd = open(argv[1], O_RDONLY | O_CLOEXEC);
    struct stat st;
    if (fd < 0 || fstat(fd, &st) != 0) { printf("mediaplay: cannot open %s\n", argv[1]); return 1; }
    AMediaExtractor* ex = AMediaExtractor_new();
    if (AMediaExtractor_setDataSourceFd(ex, fd, 0, st.st_size) != AMEDIA_OK) { printf("mediaplay: not a media file\n"); return 1; }
    const size_t tracks = AMediaExtractor_getTrackCount(ex);
    int32_t video = -1, audio = -1;
    for (size_t t = 0; t < tracks; t++) {
        AMediaFormat* f = AMediaExtractor_getTrackFormat(ex, t);
        const char* mime = NULL;
        AMediaFormat_getString(f, AMEDIAFORMAT_KEY_MIME, &mime);
        printf("mediaplay: track %zu %s\n", t, AMediaFormat_toString(f));
        if (video < 0 && mime != NULL && strncmp(mime, "video/", 6) == 0) video = (int32_t)t;
        if (audio < 0 && mime != NULL && strncmp(mime, "audio/", 6) == 0) audio = (int32_t)t;
        AMediaFormat_delete(f);
    }
    AMediaExtractor_delete(ex);
    char path[4096];
    snprintf(path, sizeof(path), "%s/video.i420", argv[2]);
    FILE* out = fopen(path, "wb");
    const int64_t frames = video >= 0 && out != NULL ? decode(fd, st.st_size, (size_t)video, out, NULL) : -1;
    if (out != NULL) fclose(out);
    struct pcm pcm = {0};
    const int64_t sound = audio >= 0 ? decode(fd, st.st_size, (size_t)audio, NULL, &pcm) : -1;
    snprintf(path, sizeof(path), "%s/audio.s16", argv[2]);
    FILE* raw = sound > 0 ? fopen(path, "wb") : NULL;
    if (raw != NULL) {
        fwrite(pcm.data, sizeof(int16_t) * (size_t)pcm.channels, pcm.frames, raw);
        fclose(raw);
    }
    const int32_t played = sound > 0 ? play(&pcm) : 1;
    free(pcm.data);
    close(fd);
    return frames > 0 && sound > 0 && played == 0 ? 0 : 1;
}
