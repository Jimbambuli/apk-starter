/*
 * What every app process has of android.media before it plays or decodes anything: AudioSystem's answers, and the entry
 * points of the classes whose natives are in libraries of their own (libwegc_audio, libwegc_player, libwegc_media, libwegc_stagefright: libpulse,
 * FFmpeg, AOSP's media stack), loaded when the app first uses one. Loading replaces these natives.
 */
#include <jni.h>
#include <stdint.h>
#include <stdio.h>

#include "audio_sys.h"
#define LOG(...) do { fprintf(stderr, "wegc-audio: " __VA_ARGS__); fputc('\n', stderr); } while (0)

int session_id(void) { static int next = 1; return __atomic_fetch_add(&next, 8, __ATOMIC_RELAXED) + 8; }

/* ================= AudioSystem ================= */
/* AudioSystem's natives talk to audioserver (AudioFlinger/AudioPolicyService). Here the desktop's sound server takes that
 * place: the values AudioTrack/AudioFormat/AudioManager read (channel and rate limits, primary output 48 kHz, 20 ms
 * frames, 40 ms latency, unique session/player ids) and NO_ERROR, empty lists, false, null for policy, device and
 * effect calls (no audio policy is modelled; volume and focus are AudioService's in the broker). The generic
 * functions ignore the arguments, which the C calling convention allows. */
static jint as_ok(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }
static jboolean as_false(JNIEnv *e, jclass c) { (void)e; (void)c; return JNI_FALSE; }
static void as_void(JNIEnv *e, jclass c) { (void)e; (void)c; }
static jfloat as_zero_f(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }
static jfloat as_one_f(JNIEnv *e, jclass c) { (void)e; (void)c; return 1; }
static jlong as_zero_j(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }
static jobject as_null(JNIEnv *e, jclass c) { (void)e; (void)c; return NULL; }
static jstring as_empty_string(JNIEnv *e, jclass c) { (void)c; return (*e)->NewStringUTF(e, ""); }
static jint as_max_channels(JNIEnv *e, jclass c) { (void)e; (void)c; return 12; }   /* FCC_LIMIT */
static jint as_max_rate(JNIEnv *e, jclass c) { (void)e; (void)c; return 192000; }   /* SAMPLE_RATE_HZ_MAX */
static jint as_min_rate(JNIEnv *e, jclass c) { (void)e; (void)c; return 4000; }     /* SAMPLE_RATE_HZ_MIN */
static jint as_new_session(JNIEnv *e, jclass c) { (void)e; (void)c; return session_id(); }
static jint as_new_id(JNIEnv *e, jclass c) { (void)e; (void)c; static int n = 1; return __atomic_fetch_add(&n, 1, __ATOMIC_RELAXED); }
/* AudioPolicyManager::setPreferredMixerAttributes: no output profile of a device supports other mixer attributes than the
 * mixer's own (getSupportedMixerAttributes lists none), so there is no compatible profile: BAD_VALUE */
static jint as_bad_value(JNIEnv *e, jclass c) { (void)e; (void)c; return -2; }
static jint as_out_rate(JNIEnv *e, jclass c) { (void)e; (void)c; return 48000; }
static jint as_out_frames(JNIEnv *e, jclass c) { (void)e; (void)c; return 960; }
static jint as_out_latency(JNIEnv *e, jclass c) { (void)e; (void)c; return 40; }
static jint ports_list(JNIEnv *e, jclass c, jobject list, jintArray gen);
static jint devices_for(JNIEnv *e, jclass c, jobject attrs, jobjectArray out, jboolean for_volume);
static jint patches_list(JNIEnv *e, jclass c, jobject list, jintArray gen);
static const JNINativeMethod system_methods[] = {
    {"native_getMaxChannelCount", "()I", as_max_channels},
    {"native_getMaxSampleRate", "()I", as_max_rate},
    {"native_getMinSampleRate", "()I", as_min_rate},
    {"muteMicrophone", "(Z)I", as_ok},
    {"isMicrophoneMuted", "()Z", as_false},
    {"isStreamActive", "(II)Z", as_false},
    {"isStreamActiveRemotely", "(II)Z", as_false},
    {"isSourceActive", "(I)Z", as_false},
    {"newAudioSessionId", "()I", as_new_session},
    {"newAudioPlayerId", "()I", as_new_id},
    {"newAudioRecorderId", "()I", as_new_id},
    {"setParameters", "(Ljava/lang/String;)I", as_ok},
    {"getParameters", "(Ljava/lang/String;)Ljava/lang/String;", as_empty_string},
    {"setDeviceConnectionState", "(ILandroid/os/Parcel;IZ)I", as_ok},
    {"getDeviceConnectionState", "(ILjava/lang/String;)I", as_ok},
    {"handleDeviceConfigChange", "(ILjava/lang/String;Ljava/lang/String;I)I", as_ok},
    {"setPhoneState", "(II)I", as_ok},
    {"setForceUse", "(II)I", as_ok},
    {"getForceUse", "(I)I", as_ok},
    {"setDeviceAbsoluteVolumeEnabled", "(ILjava/lang/String;ZI)I", as_ok},
    {"initStreamVolume", "(III)I", as_ok},
    {"setStreamVolumeIndex", "(IIZI)I", as_ok},
    {"getStreamVolumeIndex", "(II)I", as_ok},
    {"setVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;IZI)I", as_ok},
    {"getVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;I)I", as_ok},
    {"getMinVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;)I", as_ok},
    {"getMaxVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;)I", as_ok},
    {"setVolumeIndexForGroup", "(IIZI)I", as_ok},
    {"getVolumeIndexForGroup", "(II)I", as_ok},
    {"getMinVolumeIndexForGroup", "(I)I", as_ok},
    {"setMinVolumeIndexForGroup", "(II)I", as_ok},
    {"getMaxVolumeIndexForGroup", "(I)I", as_ok},
    {"setMaxVolumeIndexForGroup", "(II)I", as_ok},
    {"setMasterVolume", "(F)I", as_ok},
    {"getMasterVolume", "()F", as_one_f},
    {"setMasterMute", "(Z)I", as_ok},
    {"getMasterMute", "()Z", as_false},
    {"getDevicesForAttributes", "(Landroid/media/AudioAttributes;[Landroid/media/AudioDeviceAttributes;Z)I", devices_for},
    {"getMasterMono", "()Z", as_false},
    {"setMasterMono", "(Z)I", as_ok},
    {"setRttEnabled", "(Z)I", as_ok},
    {"getMasterBalance", "()F", as_zero_f},
    {"setMasterBalance", "(F)I", as_ok},
    {"getPrimaryOutputSamplingRate", "()I", as_out_rate},
    {"getPrimaryOutputFrameCount", "()I", as_out_frames},
    {"getOutputLatency", "(I)I", as_out_latency},
    {"setLowRamDevice", "(ZJ)I", as_ok},
    {"checkAudioFlinger", "()I", as_ok},
    {"setAudioFlingerBinder", "(Landroid/os/IBinder;)V", as_void},
    {"listAudioPorts", "(Ljava/util/ArrayList;[I)I", ports_list},
    {"getSupportedDeviceTypes", "(ILandroid/util/IntArray;)I", as_ok},
    {"createAudioPatch", "([Landroid/media/AudioPatch;[Landroid/media/AudioPortConfig;[Landroid/media/AudioPortConfig;)I", as_ok},
    {"releaseAudioPatch", "(Landroid/media/AudioPatch;)I", as_ok},
    {"listAudioPatches", "(Ljava/util/ArrayList;[I)I", patches_list},
    {"setAudioPortConfig", "(Landroid/media/AudioPortConfig;)I", as_ok},
    {"startAudioSource", "(Landroid/media/AudioPortConfig;Landroid/media/AudioAttributes;)I", as_ok},
    {"stopAudioSource", "(I)I", as_ok},
    {"native_register_dynamic_policy_callback", "()V", as_void},
    {"native_register_recording_callback", "()V", as_void},
    {"native_register_routing_callback", "()V", as_void},
    {"native_register_vol_range_init_req_callback", "()V", as_void},
    {"getAudioHwSyncForSession", "(I)I", as_ok},
    {"registerPolicyMixes", "(Ljava/util/ArrayList;Z)I", as_ok},
    {"getRegisteredPolicyMixes", "(Ljava/util/List;)I", as_ok},
    {"updatePolicyMixes", "([Landroid/media/audiopolicy/AudioMix;[Landroid/media/audiopolicy/AudioMixingRule;)I", as_ok},
    {"setUidDeviceAffinities", "(I[I[Ljava/lang/String;)I", as_ok},
    {"removeUidDeviceAffinities", "(I)I", as_ok},
    {"setUserIdDeviceAffinities", "(I[I[Ljava/lang/String;)I", as_ok},
    {"removeUserIdDeviceAffinities", "(I)I", as_ok},
    {"systemReady", "()I", as_ok},
    {"getStreamVolumeDB", "(III)F", as_zero_f},
    {"setSupportedSystemUsages", "([I)I", as_ok},
    {"setAllowedCapturePolicy", "(II)I", as_ok},
    {"getDirectPlaybackSupport", "(Landroid/media/AudioFormat;Landroid/media/AudioAttributes;)I", as_ok},
    {"native_get_offload_support", "(IIIII)I", as_ok},
    {"getMicrophones", "(Ljava/util/ArrayList;)I", as_ok},
    {"getSurroundFormats", "(Ljava/util/Map;)I", as_ok},
    {"getReportedSurroundFormats", "(Ljava/util/ArrayList;)I", as_ok},
    {"getHwOffloadFormatsSupportedForBluetoothMedia", "(ILjava/util/ArrayList;)I", as_ok},
    {"setSurroundFormatEnabled", "(IZ)I", as_ok},
    {"setActiveAssistantServicesUids", "([I)I", as_ok},
    {"setAssistantServicesUids", "([I)I", as_ok},
    {"setA11yServicesUids", "([I)I", as_ok},
    {"setCurrentImeUid", "(I)I", as_ok},
    {"isHapticPlaybackSupported", "()Z", as_false},
    {"isUltrasoundSupported", "()Z", as_false},
    {"setAudioHalPids", "([I)I", as_ok},
    {"isCallScreeningModeSupported", "()Z", as_false},
    {"setDevicesRoleForStrategy", "(II[I[Ljava/lang/String;)I", as_ok},
    {"removeDevicesRoleForStrategy", "(II[I[Ljava/lang/String;)I", as_ok},
    {"clearDevicesRoleForStrategy", "(II)I", as_ok},
    {"getDevicesForRoleAndStrategy", "(IILjava/util/List;)I", as_ok},
    {"setDevicesRoleForCapturePreset", "(II[I[Ljava/lang/String;)I", as_ok},
    {"addDevicesRoleForCapturePreset", "(II[I[Ljava/lang/String;)I", as_ok},
    {"removeDevicesRoleForCapturePreset", "(II[I[Ljava/lang/String;)I", as_ok},
    {"clearDevicesRoleForCapturePreset", "(II)I", as_ok},
    {"getDevicesForRoleAndCapturePreset", "(IILjava/util/List;)I", as_ok},
    {"setVibratorInfos", "(Ljava/util/List;)I", as_ok},
    {"nativeGetSpatializer", "(Landroid/media/INativeSpatializerCallback;)Landroid/os/IBinder;", as_null},
    {"canBeSpatialized", "(Landroid/media/AudioAttributes;Landroid/media/AudioFormat;[Landroid/media/AudioDeviceAttributes;)Z", as_false},
    {"nativeGetSoundDose", "(Landroid/media/ISoundDoseCallback;)Landroid/os/IBinder;", as_null},
    {"getDirectProfilesForAttributes", "(Landroid/media/AudioAttributes;Ljava/util/ArrayList;)I", as_ok},
    {"getSupportedMixerAttributes", "(ILjava/util/List;)I", as_ok},
    {"setPreferredMixerAttributes", "(Landroid/media/AudioAttributes;IILandroid/media/AudioMixerAttributes;)I", as_bad_value},
    {"getPreferredMixerAttributes", "(Landroid/media/AudioAttributes;ILjava/util/List;)I", as_ok},
    {"clearPreferredMixerAttributes", "(Landroid/media/AudioAttributes;II)I", as_ok},
    {"supportsBluetoothVariableLatency", "()Z", as_false},
    {"setBluetoothVariableLatencyEnabled", "(Z)I", as_ok},
    {"isBluetoothVariableLatencyEnabled", "()Z", as_false},
    {"listenForSystemPropertyChange", "(Ljava/lang/String;Ljava/lang/Runnable;)J", as_zero_j},
    {"triggerSystemPropertyUpdate", "(J)V", as_void},
    {"registerAudioVolumeGroupCallback", "(Landroid/media/INativeAudioVolumeGroupCallback;)I", as_ok},
    {"unregisterAudioVolumeGroupCallback", "(Landroid/media/INativeAudioVolumeGroupCallback;)I", as_ok},
    {"setSimulateDeviceConnections", "(Z)I", as_ok},
};

/* ================= the rest on demand ================= */
static jclass d_class;
static jboolean load(JNIEnv *e, const char *lib) {   /* false: UnsatisfiedLinkError */
    jstring s = (*e)->NewStringUTF(e, lib);
    (*e)->CallStaticVoidMethod(e, d_class, (*e)->GetStaticMethodID(e, d_class, "load", "(Ljava/lang/String;)V"), s);
    return !(*e)->ExceptionCheck(e);
}
/* class initializers: native_init of the library */
static void init(JNIEnv *e, jclass c, const char *lib) {
    if (load(e, lib)) (*e)->CallStaticVoidMethod(e, c, (*e)->GetStaticMethodID(e, c, "native_init", "()V"));
}
/* the codec classes: AOSP's media_jni (libwegc_stagefright) on the codec layer (libwegc_media). Its JNI_OnLoad registers
 * MediaRecorder's natives too: when MediaRecorder's class initializer ran before (mr_init), its real native_init is due
 * now, whichever class loads the library (else native_setup finds no fields: JNI error "fid == null") */
static int mr_pending;
static jboolean load_media(JNIEnv *e) {
    if (!load(e, "wegc_media") || !load(e, "wegc_stagefright")) return JNI_FALSE;
    if (__atomic_exchange_n(&mr_pending, 0, __ATOMIC_ACQ_REL)) {
        jclass c = (*e)->FindClass(e, "android/media/MediaRecorder");
        (*e)->CallStaticVoidMethod(e, c, (*e)->GetStaticMethodID(e, c, "native_init", "()V"));
    }
    return !(*e)->ExceptionCheck(e);
}
static void media_init(JNIEnv *e, jclass c) {
    if (load_media(e)) (*e)->CallStaticVoidMethod(e, c, (*e)->GetStaticMethodID(e, c, "native_init", "()V"));
}
/* MediaRecorder: its class initializer runs for AudioRecord too (the audio sources), so only with the first recorder */
#define SETUP_RECORDER "(Ljava/lang/Object;Ljava/lang/String;Landroid/os/Parcel;)V"
static void mr_init(JNIEnv *e, jclass c) { (void)e; (void)c; __atomic_store_n(&mr_pending, 1, __ATOMIC_RELEASE); }
static void mr_setup(JNIEnv *e, jobject t, jobject weak, jstring pkg, jobject parcel) {
    if (!load_media(e)) return;   /* runs the real native_init (mr_pending) */
    jclass c = (*e)->FindClass(e, "android/media/MediaRecorder");
    (*e)->CallVoidMethod(e, t, (*e)->GetMethodID(e, c, "native_setup", SETUP_RECORDER), weak, pkg, parcel);
}
static int (*ports_port_of)(int, uint32_t), (*ports_index_of)(int, int, uint32_t *);
void wegc_audiosys_ports(int (*port_of)(int, uint32_t), int (*index_of)(int, int, uint32_t *)) { ports_port_of = port_of; ports_index_of = index_of; }
int wegc_audiosys_port_of(JNIEnv *e, int out, uint32_t index) {
    if (!ports_port_of && !load(e, "wegc_audio")) { (*e)->ExceptionClear(e); return 0; }
    return ports_port_of ? ports_port_of(out, index) : 0;
}
int wegc_audiosys_index_of(JNIEnv *e, int out, int id, uint32_t *index) {
    if (!ports_index_of && !load(e, "wegc_audio")) { (*e)->ExceptionClear(e); return 0; }
    return ports_index_of ? ports_index_of(out, id, index) : 0;
}
static wegc_effects_active_fn fx_active;
static wegc_effects_process_fn fx_process;
void wegc_audiosys_effects(wegc_effects_active_fn active, wegc_effects_process_fn process) {
    __atomic_store_n(&fx_process, process, __ATOMIC_RELEASE); __atomic_store_n(&fx_active, active, __ATOMIC_RELEASE);
}
int wegc_audiosys_effects_active(int session, int record) {
    wegc_effects_active_fn f = __atomic_load_n(&fx_active, __ATOMIC_ACQUIRE);
    return f ? f(session, record) : 0;
}
void wegc_audiosys_effects_process(int session, int record, void *data, uint32_t frames, int enc, int rate, int channels) {
    wegc_effects_process_fn f = __atomic_load_n(&fx_process, __ATOMIC_ACQUIRE);
    if (f) f(session, record, data, frames, enc, rate, channels);
}
static void player_init(JNIEnv *e, jclass c) { init(e, c, "wegc_player"); }
/* DngCreator: AOSP's natives (of libandroid_runtime on a device) in libwegc_dng, whose JNI_OnLoad registers them; the
 * class initializer's nativeClassInit loads it */
static void dng_init(JNIEnv *e, jclass c) {
    if (load(e, "wegc_dng")) (*e)->CallStaticVoidMethod(e, c, (*e)->GetStaticMethodID(e, c, "nativeClassInit", "()V"));
}
/* ToneGenerator: AOSP's (libaudioclient, android_media_ToneGenerator) on an AudioTrack of the process, in libwegc_stagefright */
#define SETUP_TONE "(IILjava/lang/String;)V"
static void tg_setup(JNIEnv *e, jobject t, jint stream, jint volume, jstring pkg) {
    if (!load_media(e)) return;
    (*e)->CallVoidMethod(e, t, (*e)->GetMethodID(e, (*e)->FindClass(e, "android/media/ToneGenerator"), "native_setup", SETUP_TONE), stream, volume, pkg);
}
#define SETUP_MUXER "(Ljava/io/FileDescriptor;I)J"
static jlong mx_setup(JNIEnv *e, jclass c, jobject fd, jint format) {
    return load_media(e) ? (*e)->CallStaticLongMethod(e, c, (*e)->GetStaticMethodID(e, c, "nativeSetup", SETUP_MUXER), fd, format) : 0;
}
/* AudioTrack and AudioRecord: what can come before there is a stream */
#define SETUP_TRACK "(Ljava/lang/Object;Ljava/lang/Object;[IIIIII[ILandroid/os/Parcel;JZILjava/lang/Object;Ljava/lang/String;)I"
static jint at_setup(JNIEnv *e, jobject t, jobject weak, jobject attrs, jintArray rate, jint chmask, jint chidx, jint fmt, jint bufbytes,
                     jint mode, jintArray session, jobject parcel, jlong native, jboolean offload, jint encap, jobject tuner, jstring pkg) {
    if (!load(e, "wegc_audio")) return -1;
    return (*e)->CallIntMethod(e, t, (*e)->GetMethodID(e, (*e)->GetObjectClass(e, t), "native_setup", SETUP_TRACK), weak, attrs, rate, chmask,
                               chidx, fmt, bufbytes, mode, session, parcel, native, offload, encap, tuner, pkg);
}
#define SETUP_RECORD "(Ljava/lang/Object;Ljava/lang/Object;[IIIII[ILandroid/os/Parcel;JII)I"
static jint ar_setup(JNIEnv *e, jobject t, jobject weak, jobject attrs, jintArray rate, jint chmask, jint chidx, jint fmt, jint bufbytes,
                     jintArray session, jobject source, jlong native, jint sharing, jint hotword) {
    if (!load(e, "wegc_audio")) return -1;
    return (*e)->CallIntMethod(e, t, (*e)->GetMethodID(e, (*e)->GetObjectClass(e, t), "native_setup", SETUP_RECORD), weak, attrs, rate, chmask,
                               chidx, fmt, bufbytes, session, source, native, sharing, hotword);
}
static jboolean at_direct(JNIEnv *e, jclass c, jint enc, jint rate, jint mask, jint idx, jint type, jint usage, jint flags) {
    if (!load(e, "wegc_audio")) return JNI_FALSE;
    return (*e)->CallStaticBooleanMethod(e, c, (*e)->GetStaticMethodID(e, c, "native_is_direct_output_supported", "(IIIIIII)Z"), enc, rate, mask, idx, type, usage, flags);
}
static jint at_output_rate(JNIEnv *e, jclass c, jint type) {
    return load(e, "wegc_audio") ? (*e)->CallStaticIntMethod(e, c, (*e)->GetStaticMethodID(e, c, "native_get_output_sample_rate", "(I)I"), type) : 0;
}
static jint min_buff(JNIEnv *e, jclass c, jint rate, jint channels, jint format) {
    return load(e, "wegc_audio") ? (*e)->CallStaticIntMethod(e, c, (*e)->GetStaticMethodID(e, c, "native_get_min_buff_size", "(III)I"), rate, channels, format) : -1;
}
static void nop(JNIEnv *e, jobject t) { (void)e; (void)t; }   /* the finalizer of one whose constructor threw */
/* audio ports (AudioManager.getDevices, AudioDeviceCallback): the sound server's devices, in libwegc_audio (audio_ports.h) */
#define LIST_SIG "(Ljava/util/ArrayList;[I)I"
static jint ports_list(JNIEnv *e, jclass c, jobject list, jintArray gen) {
    return load(e, "wegc_audio") ? (*e)->CallStaticIntMethod(e, c, (*e)->GetStaticMethodID(e, c, "listAudioPorts", LIST_SIG), list, gen) : -1;
}
static jint devices_for(JNIEnv *e, jclass c, jobject attrs, jobjectArray out, jboolean for_volume) {   /* routing: libwegc_audio's ports */
    return load(e, "wegc_audio") ? (*e)->CallStaticIntMethod(e, c, (*e)->GetStaticMethodID(e, c, "getDevicesForAttributes",
            "(Landroid/media/AudioAttributes;[Landroid/media/AudioDeviceAttributes;Z)I"), attrs, out, for_volume) : -1;
}
static jint patches_list(JNIEnv *e, jclass c, jobject list, jintArray gen) {
    return load(e, "wegc_audio") ? (*e)->CallStaticIntMethod(e, c, (*e)->GetStaticMethodID(e, c, "listAudioPatches", LIST_SIG), list, gen) : -1;
}
static void ph_setup(JNIEnv *e, jobject t, jobject weak) {
    if (load(e, "wegc_audio"))
        (*e)->CallVoidMethod(e, t, (*e)->GetMethodID(e, (*e)->GetObjectClass(e, t), "native_setup", "(Ljava/lang/Object;)V"), weak);
}
static const JNINativeMethod port_handler_methods[] = { {"native_setup", "(Ljava/lang/Object;)V", ph_setup}, {"native_finalize", "()V", nop} };
static const JNINativeMethod recorder_methods[] = { {"native_init", "()V", mr_init}, {"native_setup", SETUP_RECORDER, mr_setup} };
static const JNINativeMethod tone_methods[] = { {"native_setup", SETUP_TONE, tg_setup}, {"native_finalize", "()V", nop} };
static const JNINativeMethod codec_methods[] = { {"native_init", "()V", media_init} };
static const JNINativeMethod player_methods[] = { {"native_init", "()V", player_init} };
static const JNINativeMethod dng_methods[] = { {"nativeClassInit", "()V", dng_init} };
static const JNINativeMethod muxer_methods[] = { {"nativeSetup", SETUP_MUXER, mx_setup} };
static const JNINativeMethod track_methods[] = {
    {"native_setup", SETUP_TRACK, at_setup}, {"native_is_direct_output_supported", "(IIIIIII)Z", at_direct},
    {"native_get_output_sample_rate", "(I)I", at_output_rate}, {"native_get_min_buff_size", "(III)I", min_buff},
    {"native_finalize", "()V", nop}, {"native_release", "()V", nop},
};
static const JNINativeMethod record_methods[] = {
    {"native_setup", SETUP_RECORD, ar_setup}, {"native_get_min_buff_size", "(III)I", min_buff},
    {"native_finalize", "()V", nop}, {"native_release", "()V", nop},
};

/* AudioProductStrategy / AudioVolumeGroup (audio policy engine): no strategies or groups are listed (no policy engine
 * here); legacy stream types map to usages as AOSP's default engine configuration (audio_policy_engine_product_strategies.xml)
 * and back, so SoundPool(int, int, int), AudioTrack(streamType...) and AudioAttributes.toLegacyStreamType work. */
static const int legacy_usage[] = {
    /* VOICE_CALL */ 2, /* SYSTEM */ 13, /* RING */ 6, /* MUSIC */ 1, /* ALARM */ 4, /* NOTIFICATION */ 5,
    /* BLUETOOTH_SCO */ 2, /* ENFORCED_AUDIBLE */ 13, /* DTMF */ 3, /* TTS */ 1, /* ACCESSIBILITY */ 11, /* ASSISTANT */ 16 };
static jint ps_list(JNIEnv *e, jclass c, jobject list) { (void)e; (void)c; (void)list; return 0; }
static jint ps_attrs_for_stream(JNIEnv *e, jclass c, jint stream, jobject builder) {
    (void)c;
    if (stream < 0 || stream >= (jint)(sizeof legacy_usage / sizeof *legacy_usage)) return 0;   /* unknown usage */
    jmethodID m = (*e)->GetMethodID(e, (*e)->GetObjectClass(e, builder), "setUsage", "(I)Landroid/media/AudioAttributes$Builder;");
    if (m) (*e)->CallObjectMethod(e, builder, m, legacy_usage[stream]);
    if ((*e)->ExceptionCheck(e)) (*e)->ExceptionClear(e);
    return 0;
}
static jint ps_stream_for_attrs(JNIEnv *e, jclass c, jobject attrs) {
    (void)c;
    jmethodID m = (*e)->GetMethodID(e, (*e)->GetObjectClass(e, attrs), "getUsage", "()I");
    jint u = m ? (*e)->CallIntMethod(e, attrs, m) : 0;
    switch (u) {
    case 2: return 0; case 3: return 8; case 4: return 4; case 5: case 7: case 8: case 9: case 10: return 5; case 6: return 2;
    case 11: return 10; case 13: return 1; case 16: return 11; default: return 3;   /* media, game, navigation, unknown */
    }
}
static const JNINativeMethod strategy_methods[] = {
    {"native_list_audio_product_strategies", "(Ljava/util/ArrayList;)I", ps_list},
    {"native_get_audio_attributes_for_legacy_stream", "(ILandroid/media/AudioAttributes$Builder;)I", ps_attrs_for_stream},
    {"native_get_legacy_stream_for_audio_attributes", "(Landroid/media/AudioAttributes;)I", ps_stream_for_attrs},
};
static const JNINativeMethod volume_group_methods[] = { {"native_list_audio_volume_groups", "(Ljava/util/ArrayList;)I", ps_list} };

// MediaDrm and MediaCrypto as on a device without a DRM plugin: no scheme is supported, so there is never an object
// (android_media_MediaDrm.cpp, android_media_MediaCrypto.cpp)
static void drm_init(JNIEnv *e, jclass c) { (void)e; (void)c; }
static jboolean drm_supported(JNIEnv *e, jbyteArray uuid) {
    if (uuid == NULL || (*e)->GetArrayLength(e, uuid) != 16)
        (*e)->ThrowNew(e, (*e)->FindClass(e, "java/lang/IllegalArgumentException"), NULL);
    return JNI_FALSE;
}
static jboolean md_supported(JNIEnv *e, jclass c, jbyteArray uuid, jstring mime, jint level) { (void)c; (void)mime; (void)level; return drm_supported(e, uuid); }
static jbyteArray md_schemes(JNIEnv *e, jclass c) { (void)c; return (*e)->NewByteArray(e, 0); }
static void md_setup(JNIEnv *e, jobject o, jobject weak, jbyteArray uuid, jstring pkg) {
    (void)o; (void)weak; (void)pkg; drm_supported(e, uuid);
    if (!(*e)->ExceptionCheck(e)) (*e)->ThrowNew(e, (*e)->FindClass(e, "android/media/UnsupportedSchemeException"), "Failed to instantiate drm object.");
}
static jboolean mc_supported(JNIEnv *e, jclass c, jbyteArray uuid) { (void)c; return drm_supported(e, uuid); }
static void mc_setup(JNIEnv *e, jobject o, jbyteArray uuid, jbyteArray init) {
    (void)o; (void)uuid; (void)init;
    (*e)->ThrowNew(e, (*e)->FindClass(e, "android/media/MediaCryptoException"), "Failed to instantiate crypto object.");
}
static void drm_release(JNIEnv *e, jobject o) { (void)e; (void)o; }
static const JNINativeMethod drm_methods[] = {
    {"native_init", "()V", drm_init}, {"isCryptoSchemeSupportedNative", "([BLjava/lang/String;I)Z", md_supported},
    {"getSupportedCryptoSchemesNative", "()[B", md_schemes}, {"native_setup", "(Ljava/lang/Object;[BLjava/lang/String;)V", md_setup},
    {"native_release", "()V", drm_release},
}, crypto_methods[] = {
    {"native_init", "()V", drm_init}, {"isCryptoSchemeSupportedNative", "([B)Z", mc_supported}, {"native_setup", "([B[B)V", mc_setup},
    {"release", "()V", drm_release}, {"native_finalize", "()V", drm_release},
};
// MediaDescrambler as on a device without a CAS HAL: the constructor finds no IMediaCasService and throws
// UnsupportedCasException, so native_setup/native_descramble are never reached; native_init only looks up fields and
// native_release has no descrambler to let go of (android_media_MediaDescrambler.cpp)
static const JNINativeMethod descrambler_methods[] = { {"native_init", "()V", drm_init}, {"native_release", "()V", drm_release} };
static void reg(JNIEnv *e, const char *cls, const JNINativeMethod *m, int n) {
    jclass c = (*e)->FindClass(e, cls);
    if (!c) { (*e)->ExceptionClear(e); LOG("no class %s", cls); return; }
    for (int i = 0; i < n; i++)   /* one by one: a method missing in this framework version does not stop the rest */
        if ((*e)->RegisterNatives(e, c, &m[i], 1) != 0) { (*e)->ExceptionClear(e); LOG("%s.%s%s not registered", cls, m[i].name, m[i].signature); }
}JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    reg(e, "android/media/AudioSystem", system_methods, sizeof system_methods / sizeof *system_methods);
    reg(e, "android/media/audiopolicy/AudioProductStrategy", strategy_methods, sizeof strategy_methods / sizeof *strategy_methods);
    reg(e, "android/media/audiopolicy/AudioVolumeGroup", volume_group_methods, 1);
    d_class = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "probe/D"));
    reg(e, "android/media/AudioTrack", track_methods, sizeof track_methods / sizeof *track_methods);
    reg(e, "android/media/AudioRecord", record_methods, sizeof record_methods / sizeof *record_methods);
    reg(e, "android/media/AudioPortEventHandler", port_handler_methods, 2);
    reg(e, "android/media/MediaRecorder", recorder_methods, sizeof recorder_methods / sizeof *recorder_methods);
    reg(e, "android/media/MediaPlayer", player_methods, 1);
    reg(e, "android/media/ToneGenerator", tone_methods, 2);
    reg(e, "android/media/MediaCodecList", codec_methods, 1);
    reg(e, "android/media/MediaCodec", codec_methods, 1);
    reg(e, "android/media/EncoderCapabilities", codec_methods, 1);
    reg(e, "android/media/DecoderCapabilities", codec_methods, 1);
    reg(e, "android/media/MediaExtractor", codec_methods, 1);
    reg(e, "android/media/MediaMetadataRetriever", codec_methods, 1);
    reg(e, "android/media/MediaHTTPConnection", codec_methods, 1);
    reg(e, "android/media/MediaCodecInfo$AudioCapabilities$AudioCapsNativeImpl", codec_methods, 1);
    reg(e, "android/media/MediaCodecInfo$VideoCapabilities$VideoCapsNativeImpl", codec_methods, 1);
    reg(e, "android/media/MediaCodecInfo$EncoderCapabilities$EncoderCapsNativeImpl", codec_methods, 1);
    reg(e, "android/media/MediaCodecInfo$CodecCapabilities$CodecCapsNativeImpl", codec_methods, 1);
    reg(e, "android/media/MediaMuxer", muxer_methods, 1);
    reg(e, "android/media/MediaDrm", drm_methods, sizeof drm_methods / sizeof *drm_methods);
    reg(e, "android/media/MediaCrypto", crypto_methods, sizeof crypto_methods / sizeof *crypto_methods);
    reg(e, "android/media/MediaDescrambler", descrambler_methods, 2);
    reg(e, "android/hardware/camera2/DngCreator", dng_methods, 1);
    return JNI_VERSION_1_6;
}
