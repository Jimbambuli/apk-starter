#pragma once
#include <C2Component.h>

#include "Interface.h"
#include "ahl_codec.h"

namespace ahl {

// libahl_media (FFmpeg), loaded with the first codec
struct Codecs {
    std::vector<ahl_codec_desc> list;
    decltype(&ahl_codec_open) open = nullptr;
    decltype(&ahl_codec_process) process = nullptr;
    decltype(&ahl_codec_encode) encode = nullptr;
    decltype(&ahl_codec_drain) drain = nullptr;
    decltype(&ahl_codec_flush) flush = nullptr;
    decltype(&ahl_codec_close) close = nullptr;
    decltype(&ahl_codec_request_key) requestKey = nullptr;
    decltype(&ahl_codec_set_bitrate) setBitrate = nullptr;
    decltype(&ahl_frame_copy) copy = nullptr;
    decltype(&ahl_frame_blit) blit = nullptr;
};
const Codecs& codecs();

std::shared_ptr<C2Component> createComponent(c2_node_id_t id, const std::shared_ptr<Interface>& interface);

}  // namespace ahl
