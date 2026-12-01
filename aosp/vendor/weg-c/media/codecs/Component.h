#pragma once
#include <C2Component.h>

#include "Interface.h"
#include "wegc_codec.h"

namespace wegc {

// libwegc_media (FFmpeg), loaded with the first codec
struct Codecs {
    std::vector<wegc_codec_desc> list;
    decltype(&wegc_codec_open) open = nullptr;
    decltype(&wegc_codec_process) process = nullptr;
    decltype(&wegc_codec_encode) encode = nullptr;
    decltype(&wegc_codec_drain) drain = nullptr;
    decltype(&wegc_codec_flush) flush = nullptr;
    decltype(&wegc_codec_close) close = nullptr;
    decltype(&wegc_codec_request_key) requestKey = nullptr;
    decltype(&wegc_codec_set_bitrate) setBitrate = nullptr;
    decltype(&wegc_frame_copy) copy = nullptr;
    decltype(&wegc_frame_blit) blit = nullptr;
};
const Codecs& codecs();

std::shared_ptr<C2Component> createComponent(c2_node_id_t id, const std::shared_ptr<Interface>& interface);

}  // namespace wegc
