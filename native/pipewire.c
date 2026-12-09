// libahl_pipewire: the playback and capture streams of the desktop's PipeWire for the audio HAL (aosp/vendor/ahl/hal/audio,
// interface pipewire.h there), all of one client of the sound server per process. The HAL's worker thread moves a stream's
// data through a ring buffer; PipeWire's process callback (its real-time thread) takes it out or puts it in, so the sound
// server's clock paces the HAL as an ALSA device's would.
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
    struct pw_thread_loop* loop;   // the client's (one per process)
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

// ---- the process's one client of the sound server, as a desktop program has one: a thread loop, its context and the
// connection, for every stream and for the graph's clock. The context loads PipeWire's client modules once; among them
// module-rt asks rtkit or the Realtime portal over D-Bus and waits for the answers (2 s each, three of them when the
// portal does not answer), which must not come again with each query of the period or each stream. Only the sound server
// that PIPEWIRE_REMOTE names is used (box.sh: the launcher's AHL_PIPEWIRE, never guessed): without one there is no client
// at all, as an audio HAL without its card.
static struct client {
    struct pw_thread_loop* loop;
    struct pw_context* context;
    struct pw_core* core;          // NULL: not connected
    struct pw_registry* registry;
    struct pw_metadata* metadata;  // "settings"
    struct spa_hook core_listener, registry_listener, metadata_listener;
    int32_t seq;
    uint8_t synced;                // the first round trip of the connection is done: the settings are known
    uint8_t broken;                // the connection failed (the sound server ended): connected again when next needed
    uint32_t quantum, force_quantum, rate, force_rate;
} pw;

static void client_create(void) {
    if (getenv("PIPEWIRE_REMOTE") == NULL) return;
    pw_init(NULL, NULL);
    pw.loop = pw_thread_loop_new("ahl-pipewire", NULL);
    if (pw.loop != NULL) pw.context = pw_context_new(pw_thread_loop_get_loop(pw.loop), NULL, 0);
    if (pw.context == NULL || pw_thread_loop_start(pw.loop) != 0) pw.context = NULL;
}

// the client, created on first use: false without a sound server named, or if PipeWire could not set it up
static uint8_t client(void) {
    static pthread_once_t once = PTHREAD_ONCE_INIT;
    pthread_once(&once, client_create);
    return pw.context != NULL;
}

// the graph's clock: the sound server's settings (metadata "settings": clock.quantum and clock.rate, or their forced
// values), kept current while connected
static int on_setting(void* d, uint32_t subject, const char* key, const char* type, const char* value) {
    (void)d; (void)type;
    if (subject != PW_ID_CORE) return 0;
    if (key == NULL) { pw.quantum = pw.force_quantum = pw.rate = pw.force_rate = 0; return 0; }   // all removed
    const uint32_t v = value != NULL ? (uint32_t)strtoul(value, NULL, 10) : 0;
    if (strcmp(key, "clock.quantum") == 0) pw.quantum = v;
    else if (strcmp(key, "clock.force-quantum") == 0) pw.force_quantum = v;
    else if (strcmp(key, "clock.rate") == 0) pw.rate = v;
    else if (strcmp(key, "clock.force-rate") == 0) pw.force_rate = v;
    return 0;
}

static const struct pw_metadata_events SETTINGS_EVENTS = { PW_VERSION_METADATA_EVENTS, .property = on_setting };

static void on_global(void* d, uint32_t id, uint32_t permissions, const char* type, uint32_t version, const struct spa_dict* props) {
    (void)d; (void)permissions; (void)version;
    if (pw.metadata != NULL || strcmp(type, PW_TYPE_INTERFACE_Metadata) != 0) return;
    const char* name = props != NULL ? spa_dict_lookup(props, PW_KEY_METADATA_NAME) : NULL;
    if (name == NULL || strcmp(name, "settings") != 0) return;
    pw.metadata = pw_registry_bind(pw.registry, id, type, PW_VERSION_METADATA, 0);
    if (pw.metadata == NULL) return;
    pw_metadata_add_listener(pw.metadata, &pw.metadata_listener, &SETTINGS_EVENTS, NULL);
    pw.seq = pw_core_sync(pw.core, PW_ID_CORE, pw.seq);   // its properties come before this round trip ends
}

static const struct pw_registry_events REGISTRY_EVENTS = { PW_VERSION_REGISTRY_EVENTS, .global = on_global };

static void on_done(void* d, uint32_t id, int seq) {
    (void)d;
    if (id != PW_ID_CORE || seq != pw.seq) return;
    pw.synced = 1;
    pw_thread_loop_signal(pw.loop, false);
}

static void on_core_error(void* d, uint32_t id, int seq, int res, const char* message) {
    (void)d; (void)seq; (void)message;
    if (id != PW_ID_CORE || res != -EPIPE) return;
    pw.broken = 1;
    pw_thread_loop_signal(pw.loop, false);
}

static const struct pw_core_events CORE_EVENTS = { PW_VERSION_CORE_EVENTS, .done = on_done, .error = on_core_error };

static void client_disconnect(void) {
    if (pw.metadata != NULL) { spa_hook_remove(&pw.metadata_listener); pw_proxy_destroy((struct pw_proxy*)pw.metadata); }
    if (pw.registry != NULL) { spa_hook_remove(&pw.registry_listener); pw_proxy_destroy((struct pw_proxy*)pw.registry); }
    if (pw.core != NULL) { spa_hook_remove(&pw.core_listener); pw_core_disconnect(pw.core); }
    pw.metadata = NULL; pw.registry = NULL; pw.core = NULL;
    pw.synced = pw.broken = 0;
    pw.quantum = pw.force_quantum = pw.rate = pw.force_rate = 0;
}

// connected and its settings known, with the loop's lock held: 0, or < 0 (-errno). A sound server that does not answer
// is not waited for: one second, as a stream's transfer gives it.
static int32_t client_connect(void) {
    if (pw.broken) client_disconnect();
    if (pw.core == NULL) {
        pw.core = pw_context_connect(pw.context, NULL, 0);
        if (pw.core == NULL) return -errno;
        pw_core_add_listener(pw.core, &pw.core_listener, &CORE_EVENTS, NULL);
        pw.registry = pw_core_get_registry(pw.core, PW_VERSION_REGISTRY, 0);
        pw_registry_add_listener(pw.registry, &pw.registry_listener, &REGISTRY_EVENTS, NULL);
        pw.seq = pw_core_sync(pw.core, PW_ID_CORE, 0);
    }
    struct timespec until;
    pw_thread_loop_get_time(pw.loop, &until, SPA_NSEC_PER_SEC);
    while (!pw.synced && !pw.broken) {
        if (pw_thread_loop_timed_wait_full(pw.loop, &until) != 0) break;
    }
    return pw.broken ? -EPIPE : pw.synced ? 0 : -ETIMEDOUT;
}

EXPORT void ahl_pw_close(ahl_pw_stream* s) {
    if (s == NULL) return;
    if (s->stream != NULL) {
        pw_thread_loop_lock(s->loop);
        pw_stream_destroy(s->stream);
        pw_thread_loop_unlock(s->loop);
    }
    free(s->data);
    free(s);
}

EXPORT int32_t ahl_pw_period(uint32_t rate, uint32_t* frames) {
    if (!client()) return -ECONNREFUSED;
    pw_thread_loop_lock(pw.loop);
    int32_t r = client_connect();
    const uint32_t quantum = pw.force_quantum != 0 ? pw.force_quantum : pw.quantum;
    const uint32_t graph = pw.force_rate != 0 ? pw.force_rate : pw.rate;
    pw_thread_loop_unlock(pw.loop);
    if (r < 0) return r;
    if (quantum == 0 || graph == 0) return -ENODATA;
    *frames = (uint32_t)(((uint64_t)quantum * rate + graph - 1) / graph);
    return 0;
}

EXPORT ahl_pw_stream* ahl_pw_open(uint8_t is_input, uint32_t rate, uint32_t channels, uint32_t format,
                                  uint32_t buffer_frames, const char* name, const char* app) {
    enum spa_audio_format f = spa_format(format);
    if (f == SPA_AUDIO_FORMAT_UNKNOWN || channels == 0 || channels > SPA_AUDIO_MAX_CHANNELS || rate == 0) return NULL;
    if (!client()) return NULL;
    struct ahl_pw_stream* s = calloc(1, sizeof(*s));
    if (s == NULL) return NULL;
    s->loop = pw.loop;
    s->input = is_input;
    s->rate = rate;
    s->stride = channels * (format == AHL_PW_S16 ? 2u : format == AHL_PW_S24_PACKED ? 3u : 4u);
    // room for two HAL buffers, so that a write of one never waits for more than the graph's next cycle
    uint64_t want = (uint64_t)buffer_frames * 2u * s->stride;
    for (s->size = 4096; s->size < want; s->size <<= 1) { }
    s->data = calloc(1, s->size);
    spa_ringbuffer_init(&s->ring);
    if (s->data == NULL) { ahl_pw_close(s); return NULL; }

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
    int32_t r = client_connect();
    if (r < 0) { pw_thread_loop_unlock(s->loop); pw_properties_free(props); ahl_pw_close(s); return NULL; }
    s->stream = pw_stream_new(pw.core, name, props);
    if (s->stream != NULL) pw_stream_add_listener(s->stream, &s->listener, &EVENTS, s);
    uint8_t pod[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(pod, sizeof(pod));
    struct spa_audio_info_raw info = { .format = f, .rate = rate, .channels = channels };
    if (channels == 1) info.position[0] = SPA_AUDIO_CHANNEL_MONO;
    else if (channels == 2) { info.position[0] = SPA_AUDIO_CHANNEL_FL; info.position[1] = SPA_AUDIO_CHANNEL_FR; }
    else SPA_FLAG_SET(info.flags, SPA_AUDIO_FLAG_UNPOSITIONED);
    const struct spa_pod* params[1] = { spa_format_audio_raw_build(&b, SPA_PARAM_EnumFormat, &info) };
    r = s->stream == NULL ? -ENOMEM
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
