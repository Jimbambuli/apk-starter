/* libwegc_audiosys (audio_sys.c), what its library and those it loads share */
#include <jni.h>
#include <stdint.h>
int session_id(void);   /* audio session ids of the process */
/* the device ports of libwegc_audio (audio_ports.h) for streams of the other libraries (MediaPlayer's routing): libwegc_audio
 * hands its two lookups over when loaded; the first use loads it. port_of: the port id of the server's sink (out) or
 * source with that index, 0: none; index_of: the server index of a port id (0: the default device), false: none */
void wegc_audiosys_ports(int (*port_of)(int out, uint32_t index), int (*index_of)(int out, int id, uint32_t *index));
int wegc_audiosys_port_of(JNIEnv *e, int out, uint32_t index);
int wegc_audiosys_index_of(JNIEnv *e, int out, int id, uint32_t *index);
