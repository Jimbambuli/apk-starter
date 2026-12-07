// libaudioaidlcommon's StreamWorker for the host build of the audio HAL. Built for the host, StreamWorker.cpp keeps the
// worker's thread id at -1 (its pthread_gettid_np is for __ANDROID__ only) while Stream.cpp's getTid() answers 0 there:
// the stream's internal exit command (cookie ^ thread id) is then never accepted and closing a stream waits forever.
// Here StreamWorker.cpp takes its __ANDROID__ branch with thread id 0, the value Stream.cpp has on the host. Its headers
// come first, without __ANDROID__ (libc++ would take bionic's headers), so the define reaches only StreamWorker.cpp's own code.
#pragma once
#include <pthread.h>
#include <sched.h>
#include <sys/resource.h>
#include "StreamWorker.h"

#define __ANDROID__ 1
#define pthread_gettid_np(thread) 0
