// seqecho SECONDS: (test, hw.sh) a program's MIDI port on the ALSA sequencer, "wegc-echo:echo": what comes to it goes back out to
// whoever subscribed to it, a note one semitone higher (so an echo is told from what was sent). Prints "ready CLIENT:PORT",
// then each event it echoes; ends after SECONDS.
#include <alsa/asoundlib.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

int main(int argc, char** argv) {
    snd_seq_t* seq;
    if (snd_seq_open(&seq, "default", SND_SEQ_OPEN_DUPLEX, SND_SEQ_NONBLOCK) < 0) { printf("no sequencer\n"); return 1; }
    snd_seq_set_client_name(seq, "wegc-echo");
    int port = snd_seq_create_simple_port(seq, "echo",
            SND_SEQ_PORT_CAP_READ | SND_SEQ_PORT_CAP_WRITE | SND_SEQ_PORT_CAP_SUBS_READ | SND_SEQ_PORT_CAP_SUBS_WRITE,
            SND_SEQ_PORT_TYPE_MIDI_GENERIC | SND_SEQ_PORT_TYPE_APPLICATION);
    if (port < 0) { printf("no port\n"); return 1; }
    printf("ready %d:%d\n", snd_seq_client_id(seq), port); fflush(stdout);
    time_t end = time(NULL) + (argc > 1 ? atoi(argv[1]) : 60);
    struct pollfd p[4];
    int n = snd_seq_poll_descriptors(seq, p, 4, POLLIN);
    while (time(NULL) < end) {
        if (poll(p, (nfds_t)n, 200) <= 0) continue;
        snd_seq_event_t* ev;
        while (snd_seq_event_input(seq, &ev) >= 0) {
            if (ev->type != SND_SEQ_EVENT_NOTEON && ev->type != SND_SEQ_EVENT_NOTEOFF && ev->type != SND_SEQ_EVENT_CONTROLLER) continue;
            printf("got type %d from %d:%d\n", ev->type, ev->source.client, ev->source.port); fflush(stdout);
            snd_seq_event_t out = *ev;
            if (out.type != SND_SEQ_EVENT_CONTROLLER) out.data.note.note++;
            snd_seq_ev_set_source(&out, port); snd_seq_ev_set_subs(&out); snd_seq_ev_set_direct(&out);
            snd_seq_event_output_direct(seq, &out);
        }
    }
    snd_seq_close(seq);
    return 0;
}
