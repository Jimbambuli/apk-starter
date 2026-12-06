/*
 * Sound of an app process (where Android has libaudioclient talking to AudioFlinger): the natives of the unchanged
 * android.media.AudioTrack and AudioRecord, on the desktop's sound server through the PulseAudio protocol (PipeWire:
 * pipewire-pulse; Flatpak: --socket=pulseaudio). PipeWire takes AudioFlinger's place (mixing, resampling, devices,
 * per-stream volume). Loaded when the app first uses either (audio_sys.c), and registered by JNI_OnLoad then.
 * Not built: offload/direct/HW A/V sync, marker and periodic position callbacks, routing callbacks, effects.
 * The audio ports and their events (audio_ports.h) on the same connection.
 */
#include <jni.h>
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static JavaVM *jvm;

#include "audio_sys.h"
#include "audio_stream.h"
#include "audio_params.h"
#include "audio_ports.h"

/* Routing of a stream (AudioTrack/AudioRecord.setPreferredDevice, getRoutedDevices): the device port (audio_ports.h) of
 * the sink or source the server plays it on or records it from. Selecting a device moves the stream there, as
 * AudioTrack::setOutputDevice reroutes the track (NO_ERROR whatever the id; an unknown one leaves it where it is),
 * 0 moves it back to the default device. */
static const ApDev *st_port_of(int out, int id, uint32_t index) {   /* by port id, or (id < 0) by server index */
    for (int i = 0; i < ap_cur.n; i++)
        if (ap_cur.d[i].out == out && (id >= 0 ? ap_cur.d[i].id == id : ap_cur.d[i].index == index)) return &ap_cur.d[i];
    return NULL;
}
static void st_moved(pa_context *c, int ok, void *u) { (void)c; (void)ok; *(int *)u = 1; pa_threaded_mainloop_signal(ml, 0); }
static jboolean st_set_device(Stream *st, jint id) {
    if (!st) return JNI_FALSE;
    if (st->nul || !ap_start()) return JNI_TRUE;
    int out = !st->record, done = 0;
    pa_threaded_mainloop_lock(ml);
    int def = out ? ap_cur.def_out : ap_cur.def_in;
    const ApDev *d = id == 0 ? (def >= 0 ? &ap_cur.d[def] : NULL) : st_port_of(out, id, 0);
    if (d) {
        uint32_t s = pa_stream_get_index(st->s);
        wait_op(out ? pa_context_move_sink_input_by_index(ctx, s, d->index, st_moved, &done)
                    : pa_context_move_source_output_by_index(ctx, s, d->index, st_moved, &done), &done);
    }
    pa_threaded_mainloop_unlock(ml);
    return JNI_TRUE;
}
/* for libahl_player (ahl_audiosys_ports) */
static int st_port_of_index(int out, uint32_t index) {
    if (!ap_start()) return 0;
    pa_threaded_mainloop_lock(ml);
    const ApDev *d = st_port_of(out, -1, index); int id = d ? d->id : 0;
    pa_threaded_mainloop_unlock(ml);
    return id;
}
static int st_index_of_port(int out, int id, uint32_t *index) {
    if (!ap_start()) return 0;
    pa_threaded_mainloop_lock(ml);
    int def = out ? ap_cur.def_out : ap_cur.def_in;
    const ApDev *d = id == 0 ? (def >= 0 ? &ap_cur.d[def] : NULL) : st_port_of(out, id, 0);
    if (d) *index = d->index;
    pa_threaded_mainloop_unlock(ml);
    return d != NULL;
}
static jintArray st_routed(JNIEnv *e, Stream *st) {
    jint id = 0;
    if (st && !st->nul && ap_start()) {
        pa_threaded_mainloop_lock(ml);
        const ApDev *d = st_port_of(!st->record, -1, pa_stream_get_device_index(st->s));
        if (d) id = d->id;
        pa_threaded_mainloop_unlock(ml);
    }
    return ap_ints(e, id ? 1 : 0, &id);
}

static int channels_of(int mask, int index_mask) {
    return __builtin_popcount(index_mask ? index_mask : mask);
}
static void set_long(JNIEnv *e, jobject o, const char *f, jlong v) {
    jclass c = (*e)->GetObjectClass(e, o);
    (*e)->SetLongField(e, o, (*e)->GetFieldID(e, c, f, "J"), v);
}
static jlong get_long(JNIEnv *e, jobject o, const char *f) {
    jclass c = (*e)->GetObjectClass(e, o);
    return (*e)->GetLongField(e, o, (*e)->GetFieldID(e, c, f, "J"));
}

/* ================= AudioTrack ================= */
typedef struct {
    Stream *st; int mode, playing, enc; uint8_t *data; size_t data_len;   /* MODE_STATIC: the shared buffer */
    int loop_start, loop_end, loop_count, marker, period, start_threshold; int64_t static_pos;
    pthread_t feeder; int feeding, stop_feed;
    Shapers shapers; Speed speed;
} Track;
#define TRACK(e, t) ((Track *)(intptr_t)get_long(e, t, "mNativeTrackInJavaObj"))

static jint at_setup(JNIEnv *e, jobject t, jobject weak, jobject attrs, jintArray rate, jint chmask, jint chidx, jint fmt,
                     jint bufbytes, jint mode, jintArray session, jobject parcel, jlong native, jboolean offload, jint encap,
                     jobject tuner, jstring pkg) {
    (void)weak; (void)attrs; (void)parcel; (void)encap; (void)tuner; (void)pkg;
    if (native != 0 || offload) return -1;                              /* AAudio/OpenSL wrapper, offload: not built */
    jint r; (*e)->GetIntArrayRegion(e, rate, 0, 1, &r); if (r == 0) r = 48000;
    int ch = channels_of(chmask, chidx);
    char name[64]; snprintf(name, sizeof name, "AudioTrack");
    Stream *st = st_open(0, r, ch, fmt, bufbytes > 0 ? bufbytes : 4096, name);
    if (!st) return -20;                                                 /* AUDIOTRACK_ERROR_SETUP_NATIVEINITFAILED */
    Track *k = calloc(1, sizeof *k); k->st = st; k->mode = mode; k->enc = fmt; k->loop_end = -1; k->speed = SPEED_DEFAULT;
    (*e)->SetIntArrayRegion(e, rate, 0, 1, &r);
    jint s; (*e)->GetIntArrayRegion(e, session, 0, 1, &s); if (s == 0) { s = session_id(); (*e)->SetIntArrayRegion(e, session, 0, 1, &s); }
    st->session = s;
    set_long(e, t, "mNativeTrackInJavaObj", (jlong)(intptr_t)k);
    return 0;
}
static void *at_feed(void *u) {   /* MODE_STATIC: play the buffer (with loops), then drain */
    Track *k = u; int loops = k->loop_count;
    size_t pos = k->static_pos * k->st->frame;
    while (!k->stop_feed && k->data) {
        size_t end = k->loop_end > 0 && loops != 0 ? (size_t)k->loop_end * k->st->frame : k->data_len;
        if (pos >= end) {
            if (loops != 0 && k->loop_end > 0) { if (loops > 0) loops--; pos = (size_t)k->loop_start * k->st->frame; continue; }
            break;
        }
        size_t n = end - pos; if (n > 4096) n = 4096;
        long w = speed_write(k->st, &k->speed, k->data + pos, n, 1);
        if (w <= 0) break;
        pos += w;
    }
    if (!k->stop_feed) { speed_drain(k->st, &k->speed); st_drain(k->st); }
    k->feeding = 0;
    return NULL;
}
static void at_stop_feed(Track *k) { if (k->feeder) { k->stop_feed = 1; pthread_join(k->feeder, NULL); k->feeder = 0; k->stop_feed = 0; } }
static void at_start(JNIEnv *e, jobject t) {
    Track *k = TRACK(e, t); if (!k) return;
    k->playing = 1; shaper_playing(&k->shapers, 1); st_cork(k->st, 0);
    if (k->mode == 0 && !k->feeding) { at_stop_feed(k); k->feeding = 1; pthread_create(&k->feeder, NULL, at_feed, k); }
}
static void at_stop(JNIEnv *e, jobject t) {   /* streaming: what was written still plays (AudioTrack.stop) */
    Track *k = TRACK(e, t); if (!k) return;
    at_stop_feed(k);
    if (k->mode == 1 && k->playing) { speed_drain(k->st, &k->speed); st_drain(k->st); }
    k->playing = 0; shaper_playing(&k->shapers, 0); st_cork(k->st, 1); st_flush(k->st); speed_flush(&k->speed); k->static_pos = 0;
}
static void at_pause(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); if (k) { k->playing = 0; shaper_playing(&k->shapers, 0); st_cork(k->st, 1); } }
static void at_flush(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); if (k && !k->playing) { st_flush(k->st); speed_flush(&k->speed); } }
static void at_release(JNIEnv *e, jobject t) {
    Track *k = TRACK(e, t); if (!k) return;
    set_long(e, t, "mNativeTrackInJavaObj", 0);
    at_stop_feed(k); shaper_free(&k->shapers); speed_flush(&k->speed); st_close(k->st); free(k->data); free(k);
}
static jint at_write_bytes(JNIEnv *e, Track *k, const uint8_t *p, jint n, jboolean blocking) {
    if (k->mode == 0) {   /* static: the data replaces the buffer (written at its start, as AudioTrack JNI does) */
        uint8_t *d = malloc(n); memcpy(d, p, n);
        free(k->data); k->data = d; k->data_len = n; return n;
    }
    return (jint)speed_write(k->st, &k->speed, p, n, blocking);
}
#define AT_WRITE(name, jt, getter, release, unit) \
static jint name(JNIEnv *e, jobject t, jt a, jint off, jint n, jint fmt, jboolean blocking) { \
    (void)fmt; Track *k = TRACK(e, t); if (!k) return -3; \
    void *p = (*e)->getter(e, a, NULL); \
    jint w = at_write_bytes(e, k, (uint8_t *)p + (size_t)off * unit, n * unit, blocking); \
    (*e)->release(e, a, p, JNI_ABORT); return w / unit; }
AT_WRITE(at_write_byte, jbyteArray, GetByteArrayElements, ReleaseByteArrayElements, 1)
AT_WRITE(at_write_short, jshortArray, GetShortArrayElements, ReleaseShortArrayElements, 2)
AT_WRITE(at_write_float, jfloatArray, GetFloatArrayElements, ReleaseFloatArrayElements, 4)
static jint at_write_native(JNIEnv *e, jobject t, jobject buf, jint pos, jint n, jint fmt, jboolean blocking) {
    (void)fmt; Track *k = TRACK(e, t); if (!k) return -3;
    uint8_t *p = (*e)->GetDirectBufferAddress(e, buf); if (!p) return -2;
    return at_write_bytes(e, k, p + pos, n, blocking);
}
static void at_set_volume(JNIEnv *e, jobject t, jfloat l, jfloat r) { Track *k = TRACK(e, t); if (k) st_volume(k->st, l, r); }
static jint at_buffer_frames(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? (jint)k->st->buffer_frames : 0; }
static jint at_set_buffer_frames(JNIEnv *e, jobject t, jint n) { Track *k = TRACK(e, t); return k ? (n < (jint)k->st->buffer_frames ? n : (jint)k->st->buffer_frames) : -3; }
static jint at_capacity(JNIEnv *e, jobject t) {
    Track *k = TRACK(e, t); if (!k) return 0;
    return k->mode == 0 ? (jint)(k->data_len / k->st->frame) : (jint)k->st->buffer_frames;
}
static jint at_set_rate(JNIEnv *e, jobject t, jint hz) {
    Track *k = TRACK(e, t); if (!k || hz <= 0) return -2;
    if (!k->st->nul) {
        pa_threaded_mainloop_lock(ml);
        pa_operation *o = pa_stream_update_sample_rate(k->st->s, hz, NULL, NULL); if (o) pa_operation_unref(o);
        pa_threaded_mainloop_unlock(ml);
    } else { k->st->nul_base = nul_consumed(k->st); k->st->nul_t0 = st_now_us(); }
    k->st->rate = hz; return 0;
}
static jint at_get_rate(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? k->st->rate : 0; }
static jint at_set_marker(JNIEnv *e, jobject t, jint m) { Track *k = TRACK(e, t); if (k) k->marker = m; return 0; }
static jint at_get_marker(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? k->marker : 0; }
static jint at_set_period(JNIEnv *e, jobject t, jint p) { Track *k = TRACK(e, t); if (k) k->period = p; return 0; }
static jint at_get_period(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? k->period : 0; }
static jint at_set_position(JNIEnv *e, jobject t, jint p) {
    Track *k = TRACK(e, t); if (!k || k->mode != 0 || k->playing) return -3; k->static_pos = p; return 0;
}
static jint at_get_position(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? (jint)(speed_position(k->st, &k->speed) + (k->mode == 0 ? k->static_pos : 0)) : 0; }
static jint at_latency(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? st_latency_ms(k->st) : 0; }
static jint at_zero(JNIEnv *e, jobject t) { (void)e; (void)t; return 0; }
static jint at_get_timestamp(JNIEnv *e, jobject t, jlongArray a) {
    Track *k = TRACK(e, t); if (!k || !k->playing) return -2;   /* ERROR: no timestamp before playback */
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    jlong v[2] = { speed_position(k->st, &k->speed), (jlong)ts.tv_sec * 1000000000 + ts.tv_nsec };
    (*e)->SetLongArrayRegion(e, a, 0, 2, v); return 0;
}
static jint at_set_loop(JNIEnv *e, jobject t, jint s, jint end, jint n) {
    Track *k = TRACK(e, t); if (!k || k->mode != 0) return -3;
    k->loop_start = s; k->loop_end = end; k->loop_count = n; return 0;
}
static jint at_reload(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); if (!k || k->mode != 0) return -3; at_stop_feed(k); k->static_pos = 0; return 0; }
static jint at_output_rate(JNIEnv *e, jclass c, jint stream) { (void)e; (void)c; (void)stream; return 48000; }
static jint min_buff(jint rate, jint ch, jint fmt) {   /* 40 ms, as a typical AudioFlinger minimum */
    pa_sample_format_t f; int bps = pa_fmt(fmt, &f);
    if (!bps || rate < 4000 || ch < 1) return -2;                    /* ERROR_BAD_VALUE */
    return (rate * 40 / 1000) * bps * ch;
}
static jint at_min_buff(JNIEnv *e, jclass c, jint rate, jint ch, jint fmt) { (void)e; (void)c; return min_buff(rate, ch, fmt); }
static jboolean at_direct(JNIEnv *e, jobject t, jint a, jint b, jint c, jint d, jint f, jint g, jint h) { return JNI_FALSE; }
static void nop(JNIEnv *e, jobject t) { (void)e; (void)t; }
static void nop_i(JNIEnv *e, jobject t, jint i) { (void)e; (void)t; (void)i; }
static void nop_s(JNIEnv *e, jobject t, jstring s) { (void)e; (void)t; (void)s; }
static void nop_ii(JNIEnv *e, jobject t, jint a, jint b) { (void)e; (void)t; (void)a; (void)b; }
static jint at_threshold_set(JNIEnv *e, jobject t, jint n) { Track *k = TRACK(e, t); if (k) k->start_threshold = n; return n; }
static jint at_threshold_get(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? (k->start_threshold ? k->start_threshold : (jint)k->st->buffer_frames) : 0; }
static jint at_aux_level(JNIEnv *e, jobject t, jfloat l) { (void)e; (void)t; (void)l; return 0; }
static jint at_shaper(JNIEnv *e, jobject t, jobject config, jobject op) {
    Track *k = TRACK(e, t); return k ? shaper_apply(e, &k->shapers, k->st, k->playing, config, op) : -38;   /* INVALID_OPERATION */
}
static jobject at_shaper_state(JNIEnv *e, jobject t, jint id) { Track *k = TRACK(e, t); return k ? shaper_state(e, &k->shapers, id) : NULL; }
static jobject at_get_params(JNIEnv *e, jobject t) {
    Track *k = TRACK(e, t);
    if (!k) { (*e)->ThrowNew(e, (*e)->FindClass(e, "java/lang/IllegalStateException"), "AudioTrack not initialized"); return NULL; }
    return speed_to(e, &k->speed);
}
static void at_set_params(JNIEnv *e, jobject t, jobject params) {
    Track *k = TRACK(e, t);
    if (!k) { (*e)->ThrowNew(e, (*e)->FindClass(e, "java/lang/IllegalStateException"), "AudioTrack not initialized"); return; }
    Speed s = k->speed;
    if (!speed_from(e, &s, params)) { (*e)->ThrowNew(e, (*e)->FindClass(e, "java/lang/IllegalArgumentException"), "arguments out of range"); return; }
    k->speed.speed = s.speed; k->speed.pitch = s.pitch; k->speed.stretch = s.stretch; k->speed.fallback = s.fallback;
    if (!k->speed.s && !speed_is_one(&s)) k->speed.in = k->st->written;   /* the position goes on from here */
}
static jobject null_obj(JNIEnv *e, jobject t) { (void)e; (void)t; return NULL; }

static jboolean at_set_device(JNIEnv *e, jobject t, jint id) { Track *k = TRACK(e, t); return st_set_device(k ? k->st : NULL, id); }
static jintArray at_routed(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return st_routed(e, k ? k->st : NULL); }
static const JNINativeMethod track_methods[] = {
    {"native_setup", "(Ljava/lang/Object;Ljava/lang/Object;[IIIIII[ILandroid/os/Parcel;JZILjava/lang/Object;Ljava/lang/String;)I", at_setup},
    {"native_is_direct_output_supported", "(IIIIIII)Z", at_direct},
    {"native_start", "()V", at_start}, {"native_stop", "()V", at_stop}, {"native_pause", "()V", at_pause},
    {"native_flush", "()V", at_flush}, {"native_finalize", "()V", at_release}, {"native_release", "()V", at_release},
    {"native_write_byte", "([BIIIZ)I", at_write_byte}, {"native_write_native_bytes", "(Ljava/nio/ByteBuffer;IIIZ)I", at_write_native},
    {"native_write_short", "([SIIIZ)I", at_write_short}, {"native_write_float", "([FIIIZ)I", at_write_float},
    {"native_setVolume", "(FF)V", at_set_volume},
    {"native_applyVolumeShaper", "(Landroid/media/VolumeShaper$Configuration;Landroid/media/VolumeShaper$Operation;)I", at_shaper},
    {"native_getVolumeShaperState", "(I)Landroid/media/VolumeShaper$State;", at_shaper_state},
    {"native_get_playback_params", "()Landroid/media/PlaybackParams;", at_get_params}, {"native_set_playback_params", "(Landroid/media/PlaybackParams;)V", at_set_params},
    {"native_get_buffer_size_frames", "()I", at_buffer_frames}, {"native_set_buffer_size_frames", "(I)I", at_set_buffer_frames},
    {"native_get_buffer_capacity_frames", "()I", at_capacity},
    {"native_set_playback_rate", "(I)I", at_set_rate}, {"native_get_playback_rate", "()I", at_get_rate},
    {"native_set_marker_pos", "(I)I", at_set_marker}, {"native_get_marker_pos", "()I", at_get_marker},
    {"native_set_pos_update_period", "(I)I", at_set_period}, {"native_get_pos_update_period", "()I", at_get_period},
    {"native_set_position", "(I)I", at_set_position}, {"native_get_position", "()I", at_get_position},
    {"native_get_latency", "()I", at_latency}, {"native_get_underrun_count", "()I", at_zero}, {"native_get_flags", "()I", at_zero},
    {"native_get_timestamp", "([J)I", at_get_timestamp}, {"native_getMetrics", "()Landroid/os/PersistableBundle;", null_obj},
    {"native_set_loop", "(III)I", at_set_loop}, {"native_reload_static", "()I", at_reload},
    {"native_get_output_sample_rate", "(I)I", at_output_rate}, {"native_get_min_buff_size", "(III)I", at_min_buff},
    {"native_setAuxEffectSendLevel", "(F)I", at_aux_level}, {"native_attachAuxEffect", "(I)I", at_set_marker /* 0 */},
    {"native_setOutputDevice", "(I)Z", at_set_device}, {"native_getRoutedDeviceIds", "()[I", at_routed},
    {"native_enableDeviceCallback", "()V", nop}, {"native_disableDeviceCallback", "()V", nop},
    {"native_getPortId", "()I", at_zero}, {"native_set_delay_padding", "(II)V", nop_ii},
    {"native_setLogSessionId", "(Ljava/lang/String;)V", nop_s}, {"native_setPlayerIId", "(I)V", nop_i},
    {"native_setStartThresholdInFrames", "(I)I", at_threshold_set}, {"native_getStartThresholdInFrames", "()I", at_threshold_get},
};

/* ================= AudioRecord ================= */
#define RECORD(e, t) ((Stream *)(intptr_t)get_long(e, t, "mNativeAudioRecordHandle"))
static int may_record(JNIEnv *e) {   /* the app's RECORD_AUDIO, decided by the broker (as AudioFlinger's recordingAllowed) */
    jclass at = (*e)->FindClass(e, "android/app/ActivityThread");
    jobject app = (*e)->CallStaticObjectMethod(e, at, (*e)->GetStaticMethodID(e, at, "currentApplication", "()Landroid/app/Application;"));
    if ((*e)->ExceptionCheck(e) || !app) { (*e)->ExceptionClear(e); return 0; }
    jclass cc = (*e)->FindClass(e, "android/content/Context");
    jstring p = (*e)->NewStringUTF(e, "android.permission.RECORD_AUDIO");
    jint r = (*e)->CallIntMethod(e, app, (*e)->GetMethodID(e, cc, "checkSelfPermission", "(Ljava/lang/String;)I"), p);
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionClear(e); return 0; }
    return r == 0;
}
static jint ar_setup(JNIEnv *e, jobject t, jobject weak, jobject attrs, jintArray rate, jint chmask, jint chidx, jint fmt,
                     jint bufbytes, jintArray session, jobject parcel, jlong native, jint hist, jint halflags) {
    (void)weak; (void)attrs; (void)parcel; (void)hist; (void)halflags;
    if (native != 0) return -20;
    if (!may_record(e)) { LOG("AudioRecord: RECORD_AUDIO not granted"); return -20; }   /* AUDIORECORD_ERROR_SETUP_NATIVEINITFAILED */
    jint r; (*e)->GetIntArrayRegion(e, rate, 0, 1, &r); if (r == 0) r = 48000;
    Stream *st = st_open(1, r, channels_of(chmask, chidx), fmt, bufbytes > 0 ? bufbytes : 4096, "AudioRecord");
    if (!st) return -20;
    (*e)->SetIntArrayRegion(e, rate, 0, 1, &r);
    jint s; (*e)->GetIntArrayRegion(e, session, 0, 1, &s); if (s == 0) { s = session_id(); (*e)->SetIntArrayRegion(e, session, 0, 1, &s); }
    st->session = s;
    static uint32_t ports;   /* unique among the process's records, and among processes by the pid (AudioFlinger: system-wide) */
    st->port = (jint)(((uint32_t)getpid() & 0x7fffu) << 16 | (__atomic_add_fetch(&ports, 1, __ATOMIC_RELAXED) & 0xffffu));
    set_long(e, t, "mNativeAudioRecordHandle", (jlong)(intptr_t)st);
    return 0;
}
/* The record session's state for the recording configurations (AudioPolicyService's onRecordingConfigurationUpdate):
 * ahl.Recordings.event(record, port, event) tells the broker's audio service. */
static jclass rec_class;   /* ahl.Recordings: on the class path (broker.dex) of every app process, the system class loader's, not AudioRecord's (boot) */
static void ar_event(JNIEnv *e, jobject t, Stream *s, jint ev) {
    if (!rec_class) {
        jclass cl = (*e)->FindClass(e, "java/lang/ClassLoader");
        jobject l = (*e)->CallStaticObjectMethod(e, cl, (*e)->GetStaticMethodID(e, cl, "getSystemClassLoader", "()Ljava/lang/ClassLoader;"));
        jstring n = (*e)->NewStringUTF(e, "ahl.Recordings");
        jobject c = l ? (*e)->CallObjectMethod(e, l, (*e)->GetMethodID(e, cl, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;"), n) : NULL;
        if (c && !(*e)->ExceptionCheck(e)) rec_class = (*e)->NewGlobalRef(e, c);
    }
    jmethodID m = rec_class ? (*e)->GetStaticMethodID(e, rec_class, "event", "(Landroid/media/AudioRecord;II)V") : NULL;
    if (m) (*e)->CallStaticVoidMethod(e, rec_class, m, t, s->port, ev);
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); LOG("AudioRecord: recording configuration not reported"); }
}
enum { REC_START = 0, REC_STOP = 1, REC_RELEASE = 3 };   /* AudioManager.RECORD_CONFIG_EVENT_* */
static jint ar_start(JNIEnv *e, jobject t, jint ev, jint session) { (void)ev; (void)session; Stream *s = RECORD(e, t); if (!s) return -3; st_cork(s, 0); ar_event(e, t, s, REC_START); return 0; }
static void ar_stop(JNIEnv *e, jobject t) { Stream *s = RECORD(e, t); if (s) { st_cork(s, 1); st_flush(s); ar_event(e, t, s, REC_STOP); } }
static void ar_release(JNIEnv *e, jobject t) { Stream *s = RECORD(e, t); if (s) { set_long(e, t, "mNativeAudioRecordHandle", 0); ar_event(e, t, s, REC_RELEASE); st_close(s); } }
static jint ar_port(JNIEnv *e, jobject t) { Stream *s = RECORD(e, t); return s ? s->port : 0; }
#define AR_READ(name, jt, getter, release, unit) \
static jint name(JNIEnv *e, jobject t, jt a, jint off, jint n, jboolean blocking) { \
    Stream *s = RECORD(e, t); if (!s) return -3; \
    void *p = (*e)->getter(e, a, NULL); \
    jint r = (jint)st_read(s, (uint8_t *)p + (size_t)off * unit, (size_t)n * unit, blocking); \
    (*e)->release(e, a, p, 0); return r / unit; }
AR_READ(ar_read_byte, jbyteArray, GetByteArrayElements, ReleaseByteArrayElements, 1)
AR_READ(ar_read_short, jshortArray, GetShortArrayElements, ReleaseShortArrayElements, 2)
AR_READ(ar_read_float, jfloatArray, GetFloatArrayElements, ReleaseFloatArrayElements, 4)
static jint ar_read_direct(JNIEnv *e, jobject t, jobject buf, jint n, jboolean blocking) {
    Stream *s = RECORD(e, t); if (!s) return -3;
    uint8_t *p = (*e)->GetDirectBufferAddress(e, buf); if (!p) return -2;
    return (jint)st_read(s, p, n, blocking);
}
static jint ar_buffer_frames(JNIEnv *e, jobject t) { Stream *s = RECORD(e, t); return s ? (jint)s->buffer_frames : 0; }
static jint ar_min_buff(JNIEnv *e, jclass c, jint rate, jint ch, jint fmt) { (void)e; (void)c; return min_buff(rate, ch, fmt); }
static jint ar_get_timestamp(JNIEnv *e, jobject t, jobject ts, jint base) {
    (void)base; Stream *s = RECORD(e, t); if (!s) return -3;
    /* frames captured until now: those read plus those on their way (server, source, this stream's buffer) */
    pa_usec_t lat = 0; int neg = 0; struct timespec now;
    pa_threaded_mainloop_lock(ml);
    int ok = pa_stream_get_latency(s->s, &lat, &neg) == 0;
    int64_t pos = s->written;
    clock_gettime(CLOCK_MONOTONIC, &now);
    pa_threaded_mainloop_unlock(ml);
    if (!ok) return -38;   /* INVALID_OPERATION: no timing information yet */
    if (!neg) pos = s->written + (int64_t)(lat * s->rate / 1000000);
    jclass c = (*e)->GetObjectClass(e, ts);
    (*e)->SetLongField(e, ts, (*e)->GetFieldID(e, c, "framePosition", "J"), pos);
    (*e)->SetLongField(e, ts, (*e)->GetFieldID(e, c, "nanoTime", "J"), (jlong)now.tv_sec * 1000000000 + now.tv_nsec);
    return 0;
}
static jint ar_mics(JNIEnv *e, jobject t, jobject list) { (void)e; (void)t; (void)list; return 0; }
static jint ar_dir(JNIEnv *e, jobject t, jint d) { (void)e; (void)t; (void)d; return 0; }
static jint ar_field(JNIEnv *e, jobject t, jfloat f) { (void)e; (void)t; (void)f; return 0; }
static jint ar_share(JNIEnv *e, jobject t, jstring p, jlong ms) { (void)e; (void)t; (void)p; (void)ms; return -38; /* INVALID_OPERATION */ }

static jboolean ar_set_device(JNIEnv *e, jobject t, jint id) { return st_set_device(RECORD(e, t), id); }
static jintArray ar_routed(JNIEnv *e, jobject t) { return st_routed(e, RECORD(e, t)); }
static const JNINativeMethod record_methods[] = {
    {"native_setup", "(Ljava/lang/Object;Ljava/lang/Object;[IIIII[ILandroid/os/Parcel;JII)I", ar_setup},
    {"native_start", "(II)I", ar_start}, {"native_stop", "()V", ar_stop},
    {"native_finalize", "()V", ar_release}, {"native_release", "()V", ar_release},
    {"native_read_in_byte_array", "([BIIZ)I", ar_read_byte}, {"native_read_in_short_array", "([SIIZ)I", ar_read_short},
    {"native_read_in_float_array", "([FIIZ)I", ar_read_float}, {"native_read_in_direct_buffer", "(Ljava/lang/Object;IZ)I", ar_read_direct},
    {"native_get_buffer_size_in_frames", "()I", ar_buffer_frames},
    {"native_set_marker_pos", "(I)I", at_set_marker /* 0, no callbacks */}, {"native_get_marker_pos", "()I", at_zero},
    {"native_set_pos_update_period", "(I)I", at_set_marker}, {"native_get_pos_update_period", "()I", at_zero},
    {"native_get_min_buff_size", "(III)I", ar_min_buff}, {"native_getMetrics", "()Landroid/os/PersistableBundle;", null_obj},
    {"native_setInputDevice", "(I)Z", ar_set_device}, {"native_getRoutedDeviceIds", "()[I", ar_routed},
    {"native_enableDeviceCallback", "()V", nop}, {"native_disableDeviceCallback", "()V", nop},
    {"native_get_timestamp", "(Landroid/media/AudioTimestamp;I)I", ar_get_timestamp},
    {"native_get_active_microphones", "(Ljava/util/ArrayList;)I", ar_mics}, {"native_getPortId", "()I", ar_port},
    {"native_set_preferred_microphone_direction", "(I)I", ar_dir}, {"native_set_preferred_microphone_field_dimension", "(F)I", ar_field},
    {"native_setLogSessionId", "(Ljava/lang/String;)V", nop_s}, {"native_shareAudioHistory", "(Ljava/lang/String;J)I", ar_share},
};

static void reg(JNIEnv *e, const char *cls, const JNINativeMethod *m, int n) {
    jclass c = (*e)->FindClass(e, cls);
    if (!c) { (*e)->ExceptionClear(e); LOG("no class %s", cls); return; }
    for (int i = 0; i < n; i++)   /* one by one: a method missing in this framework version does not stop the rest */
        if ((*e)->RegisterNatives(e, c, &m[i], 1) != 0) { (*e)->ExceptionClear(e); LOG("%s.%s%s not registered", cls, m[i].name, m[i].signature); }
}JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    ahl_audiosys_ports(st_port_of_index, st_index_of_port);
    (void)r; jvm = vm; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    reg(e, "android/media/AudioTrack", track_methods, sizeof track_methods / sizeof *track_methods);
    reg(e, "android/media/AudioRecord", record_methods, sizeof record_methods / sizeof *record_methods);
    if (ap_init(e)) {
        reg(e, "android/media/AudioSystem", ap_system_methods, sizeof ap_system_methods / sizeof *ap_system_methods);
        reg(e, "android/media/AudioPortEventHandler", ap_handler_methods, sizeof ap_handler_methods / sizeof *ap_handler_methods);
    }
    return JNI_VERSION_1_6;
}
