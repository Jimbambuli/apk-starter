// Codec2's own sources: also its logs as on a device (force included)
#pragma once
#include "wegc_media_host.h"
#ifdef __cplusplus
#include <android-base/logging.h>
#include <log/log.h>
#include <utils/Log.h>
#define __ANDROID__ 1
#include <util/C2Debug-log.h>
#undef __ANDROID__
#endif
