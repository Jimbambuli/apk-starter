/*
 * probe.AlsaMidi's natives (broker): the desktop's MIDI ports through the ALSA sequencer (hardware ports of the sound cards and
 * the ports of programs), as UsbAlsaMidiDevice brings USB MIDI into MidiService on Android. One sequencer client "APK Starter"
 * with one port: what a device sends comes to it while an app has the device's output port open (a subscription), what an app
 * sends goes to the device's port directly. Bytes <-> sequencer events: ALSA's MIDI event coder. Ports are only listed until an
 * app opens one. Without /dev/snd/seq (a Flatpak) there are none.
 */
#include <jni.h>
#include <alsa/asoundlib.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

typedef struct { snd_seq_t *seq; int port; snd_midi_event_t *enc, *dec; } Midi;
#define CAPS_IN (SND_SEQ_PORT_CAP_WRITE | SND_SEQ_PORT_CAP_SUBS_WRITE)   /* takes data: an input port of MidiDeviceInfo */
#define CAPS_OUT (SND_SEQ_PORT_CAP_READ | SND_SEQ_PORT_CAP_SUBS_READ)    /* gives data: an output port */

/* the client and its port; announcements of new and gone ports (System:Announce) to it. 0: no sequencer */
static jlong n_open(JNIEnv *e, jclass c) {
    (void)e; (void)c;
    Midi *m = calloc(1, sizeof *m);
    if (snd_seq_open(&m->seq, "default", SND_SEQ_OPEN_DUPLEX, 0) < 0) { free(m); return 0; }
    snd_seq_set_client_name(m->seq, "APK Starter");
    m->port = snd_seq_create_simple_port(m->seq, "Android apps", SND_SEQ_PORT_CAP_WRITE | SND_SEQ_PORT_CAP_READ | SND_SEQ_PORT_CAP_NO_EXPORT,
                                         SND_SEQ_PORT_TYPE_MIDI_GENERIC | SND_SEQ_PORT_TYPE_APPLICATION);
    if (m->port < 0 || snd_midi_event_new(4096, &m->enc) < 0 || snd_midi_event_new(4096, &m->dec) < 0) {
        snd_seq_close(m->seq); free(m); return 0;
    }
    snd_midi_event_no_status(m->dec, 1);   /* every message whole: MidiReceiver takes no running status */
    snd_seq_connect_from(m->seq, m->port, SND_SEQ_CLIENT_SYSTEM, SND_SEQ_PORT_SYSTEM_ANNOUNCE);
    return (jlong)(intptr_t)m;
}

/* "CLIENT PORT IN OUT CARD\tCLIENT NAME\tPORT NAME" for each MIDI port of another client that can be connected */
static jobjectArray n_list(JNIEnv *e, jclass c, jlong h) {
    (void)c; Midi *m = (Midi *)(intptr_t)h;
    jobjectArray a = (*e)->NewObjectArray(e, 256, (*e)->FindClass(e, "java/lang/String"), NULL);
    snd_seq_client_info_t *ci; snd_seq_port_info_t *pi;
    snd_seq_client_info_alloca(&ci); snd_seq_port_info_alloca(&pi);
    snd_seq_client_info_set_client(ci, -1);
    const int self = snd_seq_client_id(m->seq);
    int n = 0;
    while (n < 256 && snd_seq_query_next_client(m->seq, ci) >= 0) {
        const int cl = snd_seq_client_info_get_client(ci);
        if (cl == SND_SEQ_CLIENT_SYSTEM || cl == self) continue;
        snd_seq_port_info_set_client(pi, cl); snd_seq_port_info_set_port(pi, -1);
        while (n < 256 && snd_seq_query_next_port(m->seq, pi) >= 0) {
            const unsigned caps = snd_seq_port_info_get_capability(pi), type = snd_seq_port_info_get_type(pi);
            if (caps & SND_SEQ_PORT_CAP_NO_EXPORT || !(type & SND_SEQ_PORT_TYPE_MIDI_GENERIC)) continue;
            const int in = (caps & CAPS_IN) == CAPS_IN, out = (caps & CAPS_OUT) == CAPS_OUT;
            if (!in && !out) continue;
            char s[512];
            snprintf(s, sizeof s, "%d %d %d %d %d\t%s\t%s", cl, snd_seq_port_info_get_port(pi), in, out, snd_seq_client_info_get_card(ci),
                     snd_seq_client_info_get_name(ci), snd_seq_port_info_get_name(pi));
            jstring j = (*e)->NewStringUTF(e, s);
            (*e)->SetObjectArrayElement(e, a, n++, j); (*e)->DeleteLocalRef(e, j);
        }
    }
    return a;
}

/* what the device's port sends comes to this client (on) or no more (off) */
static jint n_connect(JNIEnv *e, jclass c, jlong h, jint client, jint port, jboolean on) {
    (void)e; (void)c; Midi *m = (Midi *)(intptr_t)h;
    return on ? snd_seq_connect_from(m->seq, m->port, client, port) : snd_seq_disconnect_from(m->seq, m->port, client, port);
}

/* bytes of an app to the device's port: as many events as they hold */
static jint n_send(JNIEnv *e, jclass c, jlong h, jint client, jint port, jbyteArray b, jint off, jint len) {
    (void)c; Midi *m = (Midi *)(intptr_t)h;
    jbyte *d = (*e)->GetByteArrayElements(e, b, NULL);
    const unsigned char *p = (const unsigned char *)d + off;
    int r = 0;
    while (len > 0) {
        snd_seq_event_t ev; snd_seq_ev_clear(&ev);
        const long k = snd_midi_event_encode(m->enc, p, len, &ev);
        if (k <= 0) { r = k < 0 ? (int)k : r; break; }
        p += k; len -= (int)k;
        if (ev.type == SND_SEQ_EVENT_NONE) continue;   /* not whole yet */
        snd_seq_ev_set_source(&ev, m->port); snd_seq_ev_set_dest(&ev, client, port); snd_seq_ev_set_direct(&ev);
        if ((r = snd_seq_event_output_direct(m->seq, &ev)) < 0) break;
    }
    (*e)->ReleaseByteArrayElements(e, b, d, JNI_ABORT);
    return r < 0 ? r : 0;
}

/* the next event (blocks): its bytes into buf, from[0..1] its client and port; -1: a port came or went; -2: the client was
 * closed; 0: an event without MIDI bytes */
static jint n_read(JNIEnv *e, jclass c, jlong h, jbyteArray buf, jintArray from) {
    (void)c; Midi *m = (Midi *)(intptr_t)h;
    snd_seq_event_t *ev;
    const int r = snd_seq_event_input(m->seq, &ev);
    if (r == -ENOSPC) return 0;   /* the client's buffer overran: events lost, go on */
    if (r < 0) return -2;
    switch (ev->type) {
    case SND_SEQ_EVENT_PORT_START: case SND_SEQ_EVENT_PORT_EXIT: case SND_SEQ_EVENT_PORT_CHANGE:
    case SND_SEQ_EVENT_CLIENT_START: case SND_SEQ_EVENT_CLIENT_EXIT: case SND_SEQ_EVENT_CLIENT_CHANGE: return -1;
    }
    unsigned char out[4096];
    const long n = snd_midi_event_decode(m->dec, out, sizeof out, ev);
    if (n <= 0) return 0;
    jint f[2] = {ev->source.client, ev->source.port};
    (*e)->SetIntArrayRegion(e, from, 0, 2, f);
    (*e)->SetByteArrayRegion(e, buf, 0, (jsize)n, (const jbyte *)out);
    return (jint)n;
}

static const JNINativeMethod methods[] = {
    {"nOpen", "()J", (void *)n_open}, {"nList", "(J)[Ljava/lang/String;", (void *)n_list},
    {"nConnect", "(JIIZ)I", (void *)n_connect}, {"nSend", "(JII[BII)I", (void *)n_send}, {"nRead", "(J[B[I)I", (void *)n_read},
};
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = (*e)->FindClass(e, "probe/AlsaMidi");
    if (!c || (*e)->RegisterNatives(e, c, methods, sizeof methods / sizeof *methods) != 0) return -1;
    return JNI_VERSION_1_6;
}
