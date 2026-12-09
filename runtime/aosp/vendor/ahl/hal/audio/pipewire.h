/*
 * The C interface of libahl_pipewire (native/pipewire.c, built against the desktop's libpipewire-0.3): one playback or
 * capture stream of the desktop's sound server. The audio HAL loads it at run time (the host build has no PipeWire).
 */
#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct ahl_pw_stream ahl_pw_stream;

/* AHL_PW_S16 / S24_PACKED / S32 / F32: interleaved PCM as the HAL's stream has it */
enum { AHL_PW_S16 = 1, AHL_PW_S24_PACKED = 2, AHL_PW_S32 = 3, AHL_PW_F32 = 4 };

/* a stream of rate Hz, channels, format; buffer_frames: what the sound server is asked to hold (latency); name: the node's
 * media name; app: "UID:PACKAGE" of the app the stream is for (an app bus), NULL for the shared streams; NULL if the
 * sound server is not reached. The sound server is the one PIPEWIRE_REMOTE names (box.sh hal), none without it; the
 * streams and the clock below are one client of it per process. */
typedef ahl_pw_stream* (*ahl_pw_open_fn)(uint8_t is_input, uint32_t rate, uint32_t channels, uint32_t format,
                                         uint32_t buffer_frames, const char* name, const char* app);
/* playback: frames of buf into the stream, waits while its buffer is full; capture: up to frames into buf, waits for data.
 * Returns the frames moved, or < 0 (-errno). */
typedef int32_t (*ahl_pw_transfer_fn)(ahl_pw_stream* s, void* buf, uint32_t frames);
/* the frames buffered between the HAL and the sound server's graph, and the graph's own delay */
typedef int64_t (*ahl_pw_delay_fn)(ahl_pw_stream* s);
/* the sound server's period (its graph's quantum, clock.quantum or clock.force-quantum of its settings) in frames at rate:
 * 0, or < 0 (-errno) if the sound server is not reached */
typedef int32_t (*ahl_pw_period_fn)(uint32_t rate, uint32_t* frames);
/* the frames between the HAL and the device (playback: written, not yet presented; capture: captured, not yet read) at the
 * graph's last cycle, and that cycle's time (CLOCK_MONOTONIC, ns): 0, or -EAGAIN before the first cycle */
typedef int32_t (*ahl_pw_position_fn)(ahl_pw_stream* s, int64_t* pending, int64_t* now_ns);
/* active (1) or paused (0); flush drops what is buffered */
typedef int32_t (*ahl_pw_set_active_fn)(ahl_pw_stream* s, uint8_t active);
typedef void (*ahl_pw_flush_fn)(ahl_pw_stream* s);
typedef void (*ahl_pw_close_fn)(ahl_pw_stream* s);

#ifdef __cplusplus
}
#endif
