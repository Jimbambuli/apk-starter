// libahl_pipewire: one playback or capture stream of the desktop's PipeWire for the audio HAL (aosp/vendor/ahl/hal/audio,
// interface pipewire.h there). The HAL's worker thread moves data through a ring buffer; PipeWire's process callback
// (its real-time thread) takes it out or puts it in, so the sound server's clock paces the HAL as an ALSA device's would.
#include <errno.h>
#include <pthread.h>
#include <pipewire/extensions/metadata.h>
#include <pipewire/pipewire.h>
#include <spa/param/audio/format-utils.h>
#include <spa/utils/ringbuffer.h>
#include <stdlib.h>
#include <string.h>

#include "pipewire.h"

#define EXPORT __attribute__((visibility("default")))

struct ahl_pw_stream {
    struct pw_thread_loop* loop;
    struct pw_stream* stream;
    struct spa_hook listener;
    struct spa_ringbuffer ring;
    uint8_t* data;
    uint32_t size;      // bytes of data, a power of two
    uint32_t stride;    // bytes per frame
    uint32_t rate;
    uint8_t input;
    int32_t error;      // -errno once the stream failed
};

static void on_process(void* d) {
    struct ahl_pw_stream* s = d;
    struct pw_buffer* b = pw_stream_dequeue_buffer(s->stream);
    if (b == NULL) return;
    struct spa_data* sd = &b->buffer->datas[0];
    if (sd->data == NULL) { pw_stream_queue_buffer(s->stream, b); return; }
    uint32_t index;
    if (s->input) {   // the graph's data into the ring, what does not fit is dropped (an overrun)
        uint32_t n = sd->chunk->size, offset = sd->chunk->offset % sd->maxsize;
        int32_t filled = spa_ringbuffer_get_write_index(&s->ring, &index);
        uint32_t room = s->size - (uint32_t)filled;
        if (n > room) n = room - room % s->stride;
        spa_ringbuffer_write_data(&s->ring, s->data, s->size, index % s->size, SPA_PTROFF(sd->data, offset, void), n);
        spa_ringbuffer_write_update(&s->ring, index + n);
    } else {          // the ring into the graph, silence where the HAL wrote nothing (an underrun)
        uint32_t want = sd->maxsize - sd->maxsize % s->stride;
        if (b->requested) { uint64_t r = b->requested * s->stride; if (r < want) want = (uint32_t)r; }
        int32_t avail = spa_ringbuffer_get_read_index(&s->ring, &index);
        uint32_t n = avail > 0 ? SPA_MIN((uint32_t)avail, want) : 0;
        spa_ringbuffer_read_data(&s->ring, s->data, s->size, index % s->size, sd->data, n);
        spa_ringbuffer_read_update(&s->ring, index + n);
        if (n < want) memset(SPA_PTROFF(sd->data, n, void), 0, want - n);
        sd->chunk->offset = 0;
        sd->chunk->stride = (int32_t)s->stride;
        sd->chunk->size = want;
    }
    pw_stream_queue_buffer(s->stream, b);
    pw_thread_loop_signal(s->loop, false);
}

static void on_state(void* d, enum pw_stream_state old, enum pw_stream_state state, const char* error) {
    struct ahl_pw_stream* s = d;
    (void)old;
    if (state == PW_STREAM_STATE_ERROR || state == PW_STREAM_STATE_UNCONNECTED) {
        if (error != NULL) pw_log_error("ahl stream: %s", error);
        s->error = -EPIPE;
    }
    pw_thread_loop_signal(s->loop, false);
}

static const struct pw_stream_events EVENTS = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_state,
    .process = on_process,
};

static enum spa_audio_format spa_format(uint32_t f) {
    switch (f) {
        case AHL_PW_S16: return SPA_AUDIO_FORMAT_S16;
        case AHL_PW_S24_PACKED: return SPA_AUDIO_FORMAT_S24;
        case AHL_PW_S32: return SPA_AUDIO_FORMAT_S32;
        case AHL_PW_F32: return SPA_AUDIO_FORMAT_F32;
        default: return SPA_AUDIO_FORMAT_UNKNOWN;
    }
}

EXPORT void ahl_pw_close(ahl_pw_stream* s) {
    if (s == NULL) return;
    if (s->loop != NULL) pw_thread_loop_stop(s->loop);
    if (s->stream != NULL) pw_stream_destroy(s->stream);
    if (s->loop != NULL) pw_thread_loop_destroy(s->loop);
    free(s->data);
    free(s);
}

static void init_pipewire(void) {
    pw_init(NULL, NULL);
}

static void init_once(void) {
    static pthread_once_t once = PTHREAD_ONCE_INIT;
    pthread_once(&once, init_pipewire);
}

// ---- the graph's period: the sound server's settings (metadata "settings": clock.quantum and clock.rate, or their forced values)
struct settings {
    struct pw_main_loop* loop;
    struct pw_core* core;
    struct pw_registry* registry;
    struct pw_metadata* metadata;
    struct spa_hook core_listener, registry_listener, metadata_listener;
    int32_t seq;
    uint32_t quantum, force_quantum, rate, force_rate;
};

static int on_setting(void* d, uint32_t subject, const char* key, const char* type, const char* value) {
    struct settings* q = d;
    (void)type;
    if (subject != PW_ID_CORE || key == NULL || value == NULL) return 0;
    const uint32_t v = (uint32_t)strtoul(value, NULL, 10);
    if (strcmp(key, "clock.quantum") == 0) q->quantum = v;
    else if (strcmp(key, "clock.force-quantum") == 0) q->force_quantum = v;
    else if (strcmp(key, "clock.rate") == 0) q->rate = v;
    else if (strcmp(key, "clock.force-rate") == 0) q->force_rate = v;
    return 0;
}

static const struct pw_metadata_events SETTINGS_EVENTS = { PW_VERSION_METADATA_EVENTS, .property = on_setting };

static void on_global(void* d, uint32_t id, uint32_t permissions, const char* type, uint32_t version, const struct spa_dict* props) {
    struct settings* q = d;
    (void)permissions; (void)version;
    if (q->metadata != NULL || strcmp(type, PW_TYPE_INTERFACE_Metadata) != 0) return;
    const char* name = props != NULL ? spa_dict_lookup(props, PW_KEY_METADATA_NAME) : NULL;
    if (name == NULL || strcmp(name, "settings") != 0) return;
    q->metadata = pw_registry_bind(q->registry, id, type, PW_VERSION_METADATA, 0);
    if (q->metadata == NULL) return;
    pw_metadata_add_listener(q->metadata, &q->metadata_listener, &SETTINGS_EVENTS, q);
    q->seq = pw_core_sync(q->core, PW_ID_CORE, q->seq);   // its properties come before this round trip ends
}

static const struct pw_registry_events REGISTRY_EVENTS = { PW_VERSION_REGISTRY_EVENTS, .global = on_global };

static void on_done(void* d, uint32_t id, int seq) {
    struct settings* q = d;
    if (id == PW_ID_CORE && seq == q->seq) pw_main_loop_quit(q->loop);
}

static void on_core_error(void* d, uint32_t id, int seq, int res, const char* message) {
    struct settings* q = d;
    (void)seq; (void)res; (void)message;
    if (id == PW_ID_CORE) pw_main_loop_quit(q->loop);
}

static const struct pw_core_events CORE_EVENTS = { PW_VERSION_CORE_EVENTS, .done = on_done, .error = on_core_error };

static void on_timeout(void* d, uint64_t expirations) {
    struct settings* q = d;
    (void)expirations;
    pw_main_loop_quit(q->loop);
}

EXPORT int32_t ahl_pw_period(uint32_t rate, uint32_t* frames) {
    init_once();
    struct settings q = { 0 };
    int32_t r = -ENOMEM;
    q.loop = pw_main_loop_new(NULL);
    struct pw_context* context = q.loop != NULL ? pw_context_new(pw_main_loop_get_loop(q.loop), NULL, 0) : NULL;
    if (context != NULL) q.core = pw_context_connect(context, NULL, 0);
    if (q.core != NULL) {
        pw_core_add_listener(q.core, &q.core_listener, &CORE_EVENTS, &q);
        q.registry = pw_core_get_registry(q.core, PW_VERSION_REGISTRY, 0);
        pw_registry_add_listener(q.registry, &q.registry_listener, &REGISTRY_EVENTS, &q);
        q.seq = pw_core_sync(q.core, PW_ID_CORE, 0);
        // a sound server that does not answer is not waited for: one second, as a stream's transfer gives it
        struct spa_source* timer = pw_loop_add_timer(pw_main_loop_get_loop(q.loop), on_timeout, &q);
        struct timespec value = { .tv_sec = 1 };
        if (timer != NULL) pw_loop_update_timer(pw_main_loop_get_loop(q.loop), timer, &value, NULL, false);
        pw_main_loop_run(q.loop);
        if (q.metadata != NULL) pw_proxy_destroy((struct pw_proxy*)q.metadata);
        pw_proxy_destroy((struct pw_proxy*)q.registry);
        pw_core_disconnect(q.core);
        const uint32_t quantum = q.force_quantum != 0 ? q.force_quantum : q.quantum;
        const uint32_t graph = q.force_rate != 0 ? q.force_rate : q.rate;
        r = -ENODATA;
        if (quantum != 0 && graph != 0) { *frames = (uint32_t)(((uint64_t)quantum * rate + graph - 1) / graph); r = 0; }
    } else if (context != NULL) {
        r = -ECONNREFUSED;
    }
    if (context != NULL) pw_context_destroy(context);
    if (q.loop != NULL) pw_main_loop_destroy(q.loop);
    return r;
}

EXPORT ahl_pw_stream* ahl_pw_open(uint8_t is_input, uint32_t rate, uint32_t channels, uint32_t format,
                                  uint32_t buffer_frames, const char* name, const char* app) {
    init_once();
    enum spa_audio_format f = spa_format(format);
    if (f == SPA_AUDIO_FORMAT_UNKNOWN || channels == 0 || channels > SPA_AUDIO_MAX_CHANNELS || rate == 0) return NULL;
    struct ahl_pw_stream* s = calloc(1, sizeof(*s));
    if (s == NULL) return NULL;
    s->input = is_input;
    s->rate = rate;
    s->stride = channels * (format == AHL_PW_S16 ? 2u : format == AHL_PW_S24_PACKED ? 3u : 4u);
    // room for two HAL buffers, so that a write of one never waits for more than the graph's next cycle
    uint64_t want = (uint64_t)buffer_frames * 2u * s->stride;
    for (s->size = 4096; s->size < want; s->size <<= 1) { }
    s->data = calloc(1, s->size);
    spa_ringbuffer_init(&s->ring);
    s->loop = pw_thread_loop_new(name, NULL);
    if (s->data == NULL || s->loop == NULL) { ahl_pw_close(s); return NULL; }

    char latency[32];
    snprintf(latency, sizeof(latency), "%u/%u", buffer_frames, rate);
    // an app's stream (app bus): its own node, named after the package (the mixer's entry), its session uid a property
    const char* package = app != NULL ? strchr(app, ':') : NULL;
    char node[160];
    if (package != NULL) snprintf(node, sizeof(node), "android.app.%.*s", (int)(package - app), app);
    struct pw_properties* props = pw_properties_new(
            PW_KEY_MEDIA_TYPE, "Audio",
            PW_KEY_MEDIA_CATEGORY, is_input ? "Capture" : "Playback",
            PW_KEY_MEDIA_ROLE, "Music",
            PW_KEY_APP_NAME, package != NULL && package[1] != '\0' ? package + 1 : "Android",
            PW_KEY_NODE_NAME, package != NULL ? node : is_input ? "android.input" : "android.output",
            PW_KEY_MEDIA_NAME, name,
            PW_KEY_NODE_LATENCY, latency,
            NULL);
    if (package != NULL) pw_properties_setf(props, "android.uid", "%.*s", (int)(package - app), app);
    pw_thread_loop_lock(s->loop);
    if (pw_thread_loop_start(s->loop) != 0) { pw_thread_loop_unlock(s->loop); pw_properties_free(props); ahl_pw_close(s); return NULL; }
    s->stream = pw_stream_new_simple(pw_thread_loop_get_loop(s->loop), name, props, &EVENTS, s);
    uint8_t pod[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(pod, sizeof(pod));
    struct spa_audio_info_raw info = { .format = f, .rate = rate, .channels = channels };
    if (channels == 1) info.position[0] = SPA_AUDIO_CHANNEL_MONO;
    else if (channels == 2) { info.position[0] = SPA_AUDIO_CHANNEL_FL; info.position[1] = SPA_AUDIO_CHANNEL_FR; }
    else SPA_FLAG_SET(info.flags, SPA_AUDIO_FLAG_UNPOSITIONED);
    const struct spa_pod* params[1] = { spa_format_audio_raw_build(&b, SPA_PARAM_EnumFormat, &info) };
    int32_t r = s->stream == NULL ? -ENOMEM
            : pw_stream_connect(s->stream, is_input ? PW_DIRECTION_INPUT : PW_DIRECTION_OUTPUT, PW_ID_ANY,
                                PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS | PW_STREAM_FLAG_RT_PROCESS, params, 1);
    pw_thread_loop_unlock(s->loop);
    if (r < 0) { ahl_pw_close(s); return NULL; }
    return s;
}

EXPORT int32_t ahl_pw_transfer(ahl_pw_stream* s, void* buf, uint32_t frames) {
    uint32_t bytes = frames * s->stride, done = 0, index, waits = 0;
    pw_thread_loop_lock(s->loop);
    while (done < bytes && s->error == 0) {
        int32_t filled = s->input ? spa_ringbuffer_get_read_index(&s->ring, &index) : spa_ringbuffer_get_write_index(&s->ring, &index);
        uint32_t n = s->input ? (uint32_t)SPA_MAX(filled, 0) : s->size - (uint32_t)filled;
        n = SPA_MIN(n, bytes - done);
        n -= n % s->stride;
        if (n == 0) {   // wait for the graph's next cycle (its signal comes from the real-time thread without the
                        // loop's lock, so not longer than 10 ms at a time); a second without one: the sound server is gone
            struct timespec until;
            pw_thread_loop_get_time(s->loop, &until, 10 * SPA_NSEC_PER_MSEC);
            if (pw_thread_loop_timed_wait_full(s->loop, &until) != 0 && ++waits >= 100) s->error = -ETIMEDOUT;
            continue;
        }
        waits = 0;
        if (s->input) {
            spa_ringbuffer_read_data(&s->ring, s->data, s->size, index % s->size, (uint8_t*)buf + done, n);
            spa_ringbuffer_read_update(&s->ring, index + n);
        } else {
            spa_ringbuffer_write_data(&s->ring, s->data, s->size, index % s->size, (const uint8_t*)buf + done, n);
            spa_ringbuffer_write_update(&s->ring, index + n);
        }
        done += n;
    }
    int32_t e = s->error;
    pw_thread_loop_unlock(s->loop);
    return done > 0 || e == 0 ? (int32_t)(done / s->stride) : e;
}

EXPORT int64_t ahl_pw_delay(ahl_pw_stream* s) {
    uint32_t index;
    struct pw_time t = { 0 };
    pw_thread_loop_lock(s->loop);
    int32_t filled = s->input ? spa_ringbuffer_get_read_index(&s->ring, &index) : spa_ringbuffer_get_write_index(&s->ring, &index);
    pw_stream_get_time_n(s->stream, &t, sizeof(t));
    pw_thread_loop_unlock(s->loop);
    int64_t graph = t.rate.denom != 0 ? t.delay * (int64_t)s->rate * t.rate.num / t.rate.denom : 0;
    return SPA_MAX(filled, 0) / (int64_t)s->stride + graph;
}

EXPORT int32_t ahl_pw_position(ahl_pw_stream* s, int64_t* pending, int64_t* now_ns) {
    uint32_t index;
    struct pw_time t = { 0 }, again = { 0 };
    int32_t filled = 0;
    // the ring's fill and the graph's time of the same cycle: its process callback runs without the loop's lock
    pw_thread_loop_lock(s->loop);
    for (uint8_t i = 0; i < 3; i++) {
        pw_stream_get_time_n(s->stream, &t, sizeof(t));
        filled = s->input ? spa_ringbuffer_get_read_index(&s->ring, &index) : spa_ringbuffer_get_write_index(&s->ring, &index);
        pw_stream_get_time_n(s->stream, &again, sizeof(again));
        if (again.now == t.now) break;
    }
    pw_thread_loop_unlock(s->loop);
    if (t.now == 0 || t.rate.denom == 0) return -EAGAIN;   // no cycle of the graph yet
    const int64_t delay = t.delay * (int64_t)s->rate * t.rate.num / t.rate.denom;
    *pending = SPA_MAX(filled, 0) / (int64_t)s->stride + (int64_t)(t.queued / s->stride) + (int64_t)t.buffered + delay;
    *now_ns = t.now;
    return 0;
}

EXPORT int32_t ahl_pw_set_active(ahl_pw_stream* s, uint8_t active) {
    pw_thread_loop_lock(s->loop);
    int32_t r = pw_stream_set_active(s->stream, active != 0);
    pw_thread_loop_unlock(s->loop);
    return r;
}

EXPORT void ahl_pw_flush(ahl_pw_stream* s) {
    pw_thread_loop_lock(s->loop);
    pw_stream_flush(s->stream, false);
    spa_ringbuffer_init(&s->ring);
    pw_thread_loop_unlock(s->loop);
}
