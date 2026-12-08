// The hardware decoders of AHL's Codec2 HAL (Decoder.cpp)
#pragma once

#include <C2Component.h>
#include <C2Config.h>
#include <util/C2InterfaceHelper.h>

#include <memory>
#include <vector>

namespace ahl::codec2 {

struct DecoderKind {
    const char* name;        // c2.ahl.avc.decoder
    const char* mediaType;   // video/avc
    uint32_t kind;           // ahl_vaapi_kind
    // the profiles and levels of AOSP's software decoder of the type (c2.android.*), the first of each the default
    std::vector<C2Config::profile_t> profiles;
    std::vector<C2Config::level_t> levels;
    std::vector<C2Config::profile_t> profiles10;   // added where the GPU decodes 10 bit of the type
    bool skipsCodecConfig;   // the codec specific data is no bitstream (VP9's and AV1's): AOSP's decoders skip it
};

// the decoders this HAL has; the store lists those the VA-API helper decodes
const std::vector<DecoderKind>& decoderKinds();
std::shared_ptr<C2Component> createDecoder(const DecoderKind& kind, c2_node_id_t id,
                                           const std::shared_ptr<C2ReflectorHelper>& reflector);
std::shared_ptr<C2ComponentInterface> createDecoderInterface(const DecoderKind& kind, c2_node_id_t id,
                                                             const std::shared_ptr<C2ReflectorHelper>& reflector);

}  // namespace ahl::codec2
