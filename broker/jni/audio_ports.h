/*
 * Audio ports of an app process (AudioSystem.listAudioPorts/listAudioPatches, AudioPortEventHandler), where Android has
 * AudioPolicyManager's device and mix ports and its patches behind libaudioclient: here the sound server's sinks and
 * sources (PulseAudio protocol; PipeWire: pipewire-pulse) are the device ports, built as android_media_AudioSystem.cpp
 * converts audio_port_v7 (AudioDevicePort with AudioProfiles, active AudioDevicePortConfig). Monitors of sinks are no
 * devices. Two mix ports stand for the streams of this process (AudioTrack/AudioRecord go to the server's default sink
 * and come from its default source), and the patches route them like AudioPolicyManager's primary output and input:
 * primary output -> default sink, default source -> primary input. One generation counts every change of either list
 * (AudioPolicyManager::curAudioPortGeneration); a change of the server's sinks or sources posts
 * AUDIOPORT_EVENT_PORT_LIST_UPDATED, a change of its default sink or source AUDIOPORT_EVENT_PATCH_LIST_UPDATED.
 * A device keeps its port id while it stays the same (sink or source, server index, active port); another active port
 * (headphones plugged into the jack) is another device, as on Android. Not built: gains, audio descriptors, setting
 * port configs or making patches (AudioSystem's answers in audio_sys.c). Included by audio_jni.c (one sound server
 * context per library).
 */
#define AP_MAX 64
typedef struct { int id, out, type, rate, channels, enc; uint32_t index; char name[128], addr[64]; } ApDev;   /* index: the server's */
typedef struct { ApDev d[AP_MAX]; int n, def_out, def_in; } ApSnap;   /* def_*: index into d, -1: none */

static ApSnap ap_cur, ap_next;
static char ap_def_sink[256], ap_def_source[256];
static int ap_started, ap_ready, ap_pending, ap_again;
static unsigned ap_gen = 1;
static jobject ap_handler;   /* weak reference to the AudioPortEventHandler (global ref) */
static struct { char key[300]; int id; } ap_ids[256];
static int ap_nids, ap_next_id = 10;   /* 1, 2: the mix ports */
enum { AP_MIX_OUT = 1, AP_MIX_IN = 2, AP_PATCH_OUT = 1, AP_PATCH_IN = 2 };

/* the same device keeps its id (AudioDeviceInfo.getId) */
static int ap_id(int out, uint32_t index, const char *port) {
    char k[300]; snprintf(k, sizeof k, "%d:%u:%s", out, index, port ? port : "");
    for (int i = 0; i < ap_nids; i++) if (!strcmp(ap_ids[i].key, k)) return ap_ids[i].id;
    int slot = ap_nids < 256 ? ap_nids++ : (ap_next_id % 256);
    snprintf(ap_ids[slot].key, sizeof ap_ids[slot].key, "%s", k); ap_ids[slot].id = ap_next_id++;
    return ap_ids[slot].id;
}

/* audio_devices_t (system/media/audio/include/system/audio-hal-enums.h) from what the server says of a device */
static int ap_type(int out, pa_proplist *pl, int port_type) {
    const char *bus = pa_proplist_gets(pl, "device.bus"), *ff = pa_proplist_gets(pl, "device.form_factor");
    const char *prof = pa_proplist_gets(pl, "api.bluez5.profile");
    if (bus && !strcmp(bus, "bluetooth")) {
        if (prof && strstr(prof, "a2dp")) return out ? 0x80 : 0x80020000;           /* BLUETOOTH_A2DP */
        if (prof && strstr(prof, "bap")) return out ? 0x20000000 : (int)0xA0000000;  /* BLE_HEADSET */
        return out ? 0x20 : (int)0x80000008;                                          /* BLUETOOTH_SCO_HEADSET */
    }
    int headset = port_type == 6 || port_type == 3 || (ff && (!strcmp(ff, "headset") || !strcmp(ff, "headphone")));
    if (bus && !strcmp(bus, "usb")) return headset ? (out ? 0x4000000 : (int)0x82000000) : (out ? 0x4000 : (int)0x80001000);
#if PA_CHECK_VERSION(14, 0, 0)
    switch (port_type) {
    case PA_DEVICE_PORT_TYPE_SPEAKER: return out ? 0x2 : (int)0x80000004;
    case PA_DEVICE_PORT_TYPE_HEADPHONES: return out ? 0x8 : (int)0x80000010;
    case PA_DEVICE_PORT_TYPE_HEADSET: return out ? 0x4 : (int)0x80000010;
    case PA_DEVICE_PORT_TYPE_LINE: return out ? 0x20000 : (int)0x80008000;
    case PA_DEVICE_PORT_TYPE_MIC: return out ? 0x2 : (int)0x80000004;
    case PA_DEVICE_PORT_TYPE_HDMI: return out ? 0x400 : (int)0x80000020;
    case PA_DEVICE_PORT_TYPE_SPDIF: return out ? 0x80000 : (int)0x80010000;
    case PA_DEVICE_PORT_TYPE_EARPIECE: case PA_DEVICE_PORT_TYPE_HANDSET: return out ? 0x1 : (int)0x80000004;
    }
#endif
    if (headset) return out ? 0x4 : (int)0x80000010;
    return out ? 0x2 : (int)0x80000004;   /* a device of another or no kind (a virtual sink or source): speaker, microphone */
}
static int ap_enc(pa_sample_format_t f) {   /* AudioFormat.ENCODING_* of the device's own format */
    switch (f) {
    case PA_SAMPLE_U8: return 3; case PA_SAMPLE_FLOAT32LE: return 4; case PA_SAMPLE_S24LE: return 21; case PA_SAMPLE_S32LE: return 22;
    default: return 2;
    }
}
static void ap_add(int out, uint32_t index, const char *name, const char *desc, pa_proplist *pl, const pa_sample_spec *ss,
                   const char *port, int port_type) {
    if (ap_next.n >= AP_MAX) return;
    ApDev *d = &ap_next.d[ap_next.n++]; memset(d, 0, sizeof *d);
    d->out = out; d->index = index; d->id = ap_id(out, index, port); d->type = ap_type(out, pl, port_type);
    d->rate = ss->rate; d->channels = ss->channels; d->enc = ap_enc(ss->format);
    snprintf(d->name, sizeof d->name, "%s", desc && *desc ? desc : name);
    const char *a = pa_proplist_gets(pl, "api.bluez5.address"), *card = pa_proplist_gets(pl, "alsa.card"), *dev = pa_proplist_gets(pl, "alsa.device");
    const char *bus = pa_proplist_gets(pl, "device.bus");
    if (bus && !strcmp(bus, "bluetooth") && a) snprintf(d->addr, sizeof d->addr, "%s", a);   /* the device's Bluetooth address */
    else if (bus && !strcmp(bus, "usb") && card) snprintf(d->addr, sizeof d->addr, "card=%s;device=%s", card, dev ? dev : "0");   /* as AOSP's USB devices */
    if (out && !strcmp(name, ap_def_sink)) ap_next.def_out = ap_next.n - 1;
    if (!out && !strcmp(name, ap_def_source)) ap_next.def_in = ap_next.n - 1;
}

static void ap_post(int what);
static void ap_refresh(void);
static void ap_done(void) {   /* the three answers are in: compare, count, tell */
    if (--ap_pending) return;
    int ports = ap_cur.n != ap_next.n || memcmp(ap_cur.d, ap_next.d, sizeof(ApDev) * ap_next.n);
    int patches = ap_cur.def_out != ap_next.def_out || ap_cur.def_in != ap_next.def_in;
    int first = !ap_ready;
    ap_cur = ap_next; ap_ready = 1;
    if (!first && (ports || patches)) { ap_gen++; ap_post(ports ? 1 : 2); }   /* AUDIOPORT_EVENT_PORT_/PATCH_LIST_UPDATED */
    pa_threaded_mainloop_signal(ml, 0);
    if (ap_again) { ap_again = 0; ap_refresh(); }
}
static void ap_sink(pa_context *c, const pa_sink_info *i, int eol, void *u) {
    (void)c; (void)u;
    if (eol) { ap_done(); return; }
    ap_add(1, i->index, i->name, i->description, i->proplist, &i->sample_spec, i->active_port ? i->active_port->name : NULL,
#if PA_CHECK_VERSION(14, 0, 0)
           i->active_port ? (int)i->active_port->type : 0);
#else
           0);
#endif
}
static void ap_source(pa_context *c, const pa_source_info *i, int eol, void *u) {
    (void)c; (void)u;
    if (eol) { ap_done(); return; }
    if (i->monitor_of_sink != PA_INVALID_INDEX) return;   /* what a sink plays is no device */
    ap_add(0, i->index, i->name, i->description, i->proplist, &i->sample_spec, i->active_port ? i->active_port->name : NULL,
#if PA_CHECK_VERSION(14, 0, 0)
           i->active_port ? (int)i->active_port->type : 0);
#else
           0);
#endif
}
static void ap_server(pa_context *c, const pa_server_info *i, void *u) {
    (void)u;
    snprintf(ap_def_sink, sizeof ap_def_sink, "%s", i && i->default_sink_name ? i->default_sink_name : "");
    snprintf(ap_def_source, sizeof ap_def_source, "%s", i && i->default_source_name ? i->default_source_name : "");
    /* the lists after the defaults: their entries are compared with the names */
    pa_operation *o = pa_context_get_sink_info_list(c, ap_sink, NULL); if (o) pa_operation_unref(o); else ap_done();
    o = pa_context_get_source_info_list(c, ap_source, NULL); if (o) pa_operation_unref(o); else ap_done();
    ap_done();
}
static void ap_refresh(void) {   /* main loop thread or locked */
    if (ap_pending) { ap_again = 1; return; }
    memset(&ap_next, 0, sizeof ap_next); ap_next.def_out = ap_next.def_in = -1; ap_pending = 3;
    pa_operation *o = pa_context_get_server_info(ctx, ap_server, NULL);
    if (o) pa_operation_unref(o); else { ap_pending = 1; ap_done(); }
}
static void ap_event(pa_context *c, pa_subscription_event_type_t t, uint32_t idx, void *u) {
    (void)c; (void)t; (void)idx; (void)u;
    ap_refresh();
}
/* the sound server connection and the first lists; false without a server */
static int ap_start(void) {
    if (!pulse()) return 0;
    pa_threaded_mainloop_lock(ml);
    if (!ap_started) {
        ap_started = 1;
        pa_context_set_subscribe_callback(ctx, ap_event, NULL);
        pa_operation *o = pa_context_subscribe(ctx, PA_SUBSCRIPTION_MASK_SINK | PA_SUBSCRIPTION_MASK_SOURCE | PA_SUBSCRIPTION_MASK_SERVER, NULL, NULL);
        if (o) pa_operation_unref(o);
        ap_refresh();
    }
    while (!ap_ready && pa_context_get_state(ctx) == PA_CONTEXT_READY) pa_threaded_mainloop_wait(ml);
    pa_threaded_mainloop_unlock(ml);
    return ap_ready;
}

/* ---- Java side ---- */
static jclass ap_c_handler, ap_c_list, ap_c_profile, ap_c_handle, ap_c_dport, ap_c_mport, ap_c_dcfg, ap_c_mcfg, ap_c_gain, ap_c_patch, ap_c_pcfg;
static jmethodID ap_m_post, ap_m_list, ap_m_add, ap_m_profile, ap_m_handle, ap_m_dport, ap_m_mport, ap_m_dcfg, ap_m_mcfg, ap_m_patch;
static jfieldID ap_f_active;

static void ap_post(int what) {   /* main loop thread: AudioPortEventHandler.postEventFromNative */
    if (!ap_handler) return;
    JNIEnv *e;
    if ((*jvm)->GetEnv(jvm, (void **)&e, JNI_VERSION_1_6) != JNI_OK && (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL) != JNI_OK) return;
    (*e)->CallStaticVoidMethod(e, ap_c_handler, ap_m_post, ap_handler, what, 0, 0, NULL);
    if ((*e)->ExceptionCheck(e)) (*e)->ExceptionClear(e);
}
static jintArray ap_ints(JNIEnv *e, int n, const jint *v) { jintArray a = (*e)->NewIntArray(e, n); if (n) (*e)->SetIntArrayRegion(e, a, 0, n, v); return a; }
static int ap_mask(int out, int ch) {   /* AudioFormat.CHANNEL_OUT_* / CHANNEL_IN_*; 0: only the index mask */
    if (!out) return ch == 1 ? 0x10 : ch == 2 ? 0xc : 0;
    switch (ch) { case 1: return 0x4; case 2: return 0xc; case 4: return 0xcc; case 6: return 0xfc; case 8: return 0x18fc; }
    return 0;
}
/* profiles: the encodings an AudioTrack/AudioRecord of this process can have on the device, at the device's rate and channels */
static jobject ap_profiles(JNIEnv *e, int out, int rate, int ch) {
    static const jint encs[] = {2, 3, 4, 21, 22};
    jobject l = (*e)->NewObject(e, ap_c_list, ap_m_list);
    jint m = ap_mask(out, ch), idx = ch >= 1 && ch < 31 ? (1 << ch) - 1 : 0;
    for (unsigned i = 0; i < sizeof encs / sizeof *encs; i++) {
        jintArray r = ap_ints(e, 1, &rate), cm = ap_ints(e, m ? 1 : 0, &m), ci = ap_ints(e, 1, &idx);
        jobject p = (*e)->NewObject(e, ap_c_profile, ap_m_profile, encs[i], r, cm, ci, 0 /* AUDIO_ENCAPSULATION_TYPE_NONE */);
        (*e)->CallBooleanMethod(e, l, ap_m_add, p);
        (*e)->DeleteLocalRef(e, p); (*e)->DeleteLocalRef(e, r); (*e)->DeleteLocalRef(e, cm); (*e)->DeleteLocalRef(e, ci);
    }
    return l;
}
static jobject ap_device(JNIEnv *e, const ApDev *d) {
    jobject h = (*e)->NewObject(e, ap_c_handle, ap_m_handle, d->id), prof = ap_profiles(e, d->out, d->rate, d->channels);
    jobjectArray gains = (*e)->NewObjectArray(e, 0, ap_c_gain, NULL);
    jstring name = (*e)->NewStringUTF(e, d->name), addr = (*e)->NewStringUTF(e, d->addr);
    jintArray none = ap_ints(e, 0, NULL), none2 = ap_ints(e, 0, NULL);
    jobject desc = (*e)->NewObject(e, ap_c_list, ap_m_list);
    jobject p = (*e)->NewObject(e, ap_c_dport, ap_m_dport, h, name, prof, gains, d->type, addr, 0, none, none2, desc);
    if (p) {
        jobject cfg = (*e)->NewObject(e, ap_c_dcfg, ap_m_dcfg, p, d->rate, ap_mask(d->out, d->channels), d->enc, NULL);
        (*e)->SetObjectField(e, p, ap_f_active, cfg);
        (*e)->DeleteLocalRef(e, cfg);
    }
    (*e)->DeleteLocalRef(e, h); (*e)->DeleteLocalRef(e, prof); (*e)->DeleteLocalRef(e, gains); (*e)->DeleteLocalRef(e, name);
    (*e)->DeleteLocalRef(e, addr); (*e)->DeleteLocalRef(e, none); (*e)->DeleteLocalRef(e, none2); (*e)->DeleteLocalRef(e, desc);
    return p;
}
/* the mix ports: the streams of AudioTrack (48 kHz, AudioSystem.getPrimaryOutputSamplingRate) and AudioRecord */
static jobject ap_mix(JNIEnv *e, int out) {
    int id = out ? AP_MIX_OUT : AP_MIX_IN, ch = out ? 2 : 1, rate = 48000;
    jobject h = (*e)->NewObject(e, ap_c_handle, ap_m_handle, id), prof = ap_profiles(e, out, rate, ch);
    jobjectArray gains = (*e)->NewObjectArray(e, 0, ap_c_gain, NULL);
    jstring name = (*e)->NewStringUTF(e, out ? "primary output" : "primary input");
    jobject p = (*e)->NewObject(e, ap_c_mport, ap_m_mport, h, id, out ? 1 : 2 /* ROLE_SOURCE, ROLE_SINK */, name, prof, gains);
    if (p) {
        jobject cfg = (*e)->NewObject(e, ap_c_mcfg, ap_m_mcfg, p, rate, ap_mask(out, ch), 2, NULL);
        (*e)->SetObjectField(e, p, ap_f_active, cfg);
        (*e)->DeleteLocalRef(e, cfg);
    }
    (*e)->DeleteLocalRef(e, h); (*e)->DeleteLocalRef(e, prof); (*e)->DeleteLocalRef(e, gains); (*e)->DeleteLocalRef(e, name);
    return p;
}
static jobject ap_active(JNIEnv *e, jobject port) {
    return port ? (*e)->GetObjectField(e, port, ap_f_active) : NULL;
}
static int ap_snapshot(ApSnap *s, unsigned *gen) {
    if (!ap_start()) { s->n = 0; s->def_out = s->def_in = -1; *gen = ap_gen; return 0; }
    pa_threaded_mainloop_lock(ml); *s = ap_cur; *gen = ap_gen; pa_threaded_mainloop_unlock(ml);
    return 1;
}
static int ap_set_gen(JNIEnv *e, jintArray g, unsigned gen) {
    if (!g || (*e)->GetArrayLength(e, g) != 1) return 0;
    jint v = (jint)gen; (*e)->SetIntArrayRegion(e, g, 0, 1, &v); return 1;
}
static jint ap_list_ports(JNIEnv *e, jclass c, jobject list, jintArray g) {
    (void)c;
    if (!list || !(*e)->IsInstanceOf(e, list, ap_c_list) || !g || (*e)->GetArrayLength(e, g) != 1) return -2;   /* AUDIO_JAVA_BAD_VALUE */
    static ApSnap s; unsigned gen;   /* static: 64 devices are too large for the stack of some threads */
    static pthread_mutex_t lk = PTHREAD_MUTEX_INITIALIZER; pthread_mutex_lock(&lk);
    int server = ap_snapshot(&s, &gen);
    for (int i = 0; i < s.n; i++) {
        jobject p = ap_device(e, &s.d[i]);
        if (!p) { pthread_mutex_unlock(&lk); return -1; }
        (*e)->CallBooleanMethod(e, list, ap_m_add, p); (*e)->DeleteLocalRef(e, p);
    }
    for (int out = 1; server && out >= 0; out--) {
        jobject p = ap_mix(e, out);
        (*e)->CallBooleanMethod(e, list, ap_m_add, p); (*e)->DeleteLocalRef(e, p);
    }
    pthread_mutex_unlock(&lk);
    return ap_set_gen(e, g, gen) ? 0 : -1;
}
static jobject ap_patch(JNIEnv *e, int id, jobject src_port, jobject sink_port) {
    jobject h = (*e)->NewObject(e, ap_c_handle, ap_m_handle, id);
    jobjectArray src = (*e)->NewObjectArray(e, 1, ap_c_pcfg, NULL), sink = (*e)->NewObjectArray(e, 1, ap_c_pcfg, NULL);
    jobject a = ap_active(e, src_port), b = ap_active(e, sink_port);
    (*e)->SetObjectArrayElement(e, src, 0, a); (*e)->SetObjectArrayElement(e, sink, 0, b);
    jobject p = (*e)->NewObject(e, ap_c_patch, ap_m_patch, h, src, sink);
    (*e)->DeleteLocalRef(e, h); (*e)->DeleteLocalRef(e, src); (*e)->DeleteLocalRef(e, sink); (*e)->DeleteLocalRef(e, a); (*e)->DeleteLocalRef(e, b);
    return p;
}
static jint ap_list_patches(JNIEnv *e, jclass c, jobject list, jintArray g) {
    (void)c;
    if (!list || !(*e)->IsInstanceOf(e, list, ap_c_list) || !g || (*e)->GetArrayLength(e, g) != 1) return -2;
    static ApSnap s; unsigned gen;
    static pthread_mutex_t lk = PTHREAD_MUTEX_INITIALIZER; pthread_mutex_lock(&lk);
    ap_snapshot(&s, &gen);
    for (int out = 1; out >= 0; out--) {
        int di = out ? s.def_out : s.def_in;
        if (di < 0) continue;
        jobject dev = ap_device(e, &s.d[di]), mix = ap_mix(e, out);
        jobject p = out ? ap_patch(e, AP_PATCH_OUT, mix, dev) : ap_patch(e, AP_PATCH_IN, dev, mix);
        if (p) (*e)->CallBooleanMethod(e, list, ap_m_add, p);
        (*e)->DeleteLocalRef(e, p); (*e)->DeleteLocalRef(e, dev); (*e)->DeleteLocalRef(e, mix);
    }
    pthread_mutex_unlock(&lk);
    return ap_set_gen(e, g, gen) ? 0 : -1;
}
/* AudioPortEventHandler: one per process (AudioManager's static one) */
static void ap_setup(JNIEnv *e, jobject t, jobject weak) {
    (void)t;
    jobject w = (*e)->NewGlobalRef(e, weak);
    if (pulse()) {
        pa_threaded_mainloop_lock(ml);
        jobject old = ap_handler; ap_handler = w;
        pa_threaded_mainloop_unlock(ml);
        if (old) (*e)->DeleteGlobalRef(e, old);
        ap_start();
    } else (*e)->DeleteGlobalRef(e, w);
}
static void ap_finalize(JNIEnv *e, jobject t) {
    (void)t;
    if (!ml) return;
    pa_threaded_mainloop_lock(ml);
    jobject old = ap_handler; ap_handler = NULL;
    pa_threaded_mainloop_unlock(ml);
    if (old) (*e)->DeleteGlobalRef(e, old);
}

/* AudioSystem.getDevicesForAttributes (AudioPolicyManager::getDevicesForAttributes): the device the patches above route the
 * attributes to, a capture source from the default source, everything else to the default sink; none without a server */
static jint ap_devices_for(JNIEnv *e, jclass c, jobject attrs, jobjectArray out, jboolean for_volume) {
    (void)c; (void)for_volume;
    if (!attrs || !out || (*e)->GetArrayLength(e, out) < 1) return -2;   /* AUDIO_JAVA_BAD_VALUE */
    jclass ac = (*e)->GetObjectClass(e, attrs), dc = (*e)->FindClass(e, "android/media/AudioDeviceAttributes");
    int capture = (*e)->CallIntMethod(e, attrs, (*e)->GetMethodID(e, ac, "getCapturePreset", "()I")) != -1;   /* AUDIO_SOURCE_INVALID */
    static ApSnap s; unsigned gen;
    static pthread_mutex_t lk = PTHREAD_MUTEX_INITIALIZER; pthread_mutex_lock(&lk);
    ap_snapshot(&s, &gen);
    int def = capture ? s.def_in : s.def_out;
    jobject d = def < 0 ? NULL : (*e)->NewObject(e, dc, (*e)->GetMethodID(e, dc, "<init>", "(ILjava/lang/String;)V"), s.d[def].type, (*e)->NewStringUTF(e, s.d[def].addr));
    pthread_mutex_unlock(&lk);
    if (d) (*e)->SetObjectArrayElement(e, out, 0, d);
    return 0;
}
static const JNINativeMethod ap_system_methods[] = {
    {"listAudioPorts", "(Ljava/util/ArrayList;[I)I", ap_list_ports},
    {"listAudioPatches", "(Ljava/util/ArrayList;[I)I", ap_list_patches},
    {"getDevicesForAttributes", "(Landroid/media/AudioAttributes;[Landroid/media/AudioDeviceAttributes;Z)I", ap_devices_for},
};
static const JNINativeMethod ap_handler_methods[] = {
    {"native_setup", "(Ljava/lang/Object;)V", ap_setup}, {"native_finalize", "()V", ap_finalize},
};
static jclass ap_class(JNIEnv *e, const char *n) { jclass c = (*e)->FindClass(e, n); return c ? (*e)->NewGlobalRef(e, c) : NULL; }
static int ap_init(JNIEnv *e) {   /* JNI_OnLoad: classes and methods as android_media_AudioSystem.cpp's register_android_media_AudioSystem */
    ap_c_handler = ap_class(e, "android/media/AudioPortEventHandler"); ap_c_list = ap_class(e, "java/util/ArrayList");
    ap_c_profile = ap_class(e, "android/media/AudioProfile"); ap_c_handle = ap_class(e, "android/media/AudioHandle");
    ap_c_dport = ap_class(e, "android/media/AudioDevicePort"); ap_c_mport = ap_class(e, "android/media/AudioMixPort");
    ap_c_dcfg = ap_class(e, "android/media/AudioDevicePortConfig"); ap_c_mcfg = ap_class(e, "android/media/AudioMixPortConfig");
    ap_c_gain = ap_class(e, "android/media/AudioGain"); ap_c_patch = ap_class(e, "android/media/AudioPatch");
    ap_c_pcfg = ap_class(e, "android/media/AudioPortConfig");
    jclass port = (*e)->FindClass(e, "android/media/AudioPort");
    if (!ap_c_handler || !ap_c_profile || !ap_c_dport || !ap_c_mport || !ap_c_patch || !port) { (*e)->ExceptionClear(e); return 0; }
    ap_m_post = (*e)->GetStaticMethodID(e, ap_c_handler, "postEventFromNative", "(Ljava/lang/Object;IIILjava/lang/Object;)V");
    ap_m_list = (*e)->GetMethodID(e, ap_c_list, "<init>", "()V");
    ap_m_add = (*e)->GetMethodID(e, ap_c_list, "add", "(Ljava/lang/Object;)Z");
    ap_m_profile = (*e)->GetMethodID(e, ap_c_profile, "<init>", "(I[I[I[II)V");
    ap_m_handle = (*e)->GetMethodID(e, ap_c_handle, "<init>", "(I)V");
    ap_m_dport = (*e)->GetMethodID(e, ap_c_dport, "<init>",
        "(Landroid/media/AudioHandle;Ljava/lang/String;Ljava/util/List;[Landroid/media/AudioGain;ILjava/lang/String;I[I[ILjava/util/List;)V");
    ap_m_mport = (*e)->GetMethodID(e, ap_c_mport, "<init>", "(Landroid/media/AudioHandle;IILjava/lang/String;Ljava/util/List;[Landroid/media/AudioGain;)V");
    ap_m_dcfg = (*e)->GetMethodID(e, ap_c_dcfg, "<init>", "(Landroid/media/AudioDevicePort;IIILandroid/media/AudioGainConfig;)V");
    ap_m_mcfg = (*e)->GetMethodID(e, ap_c_mcfg, "<init>", "(Landroid/media/AudioMixPort;IIILandroid/media/AudioGainConfig;)V");
    ap_m_patch = (*e)->GetMethodID(e, ap_c_patch, "<init>", "(Landroid/media/AudioHandle;[Landroid/media/AudioPortConfig;[Landroid/media/AudioPortConfig;)V");
    ap_f_active = (*e)->GetFieldID(e, port, "mActiveConfig", "Landroid/media/AudioPortConfig;");
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); return 0; }
    return 1;
}
