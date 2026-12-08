// The hardware decoders of AHL's Codec2 HAL (Decoder.cpp)
#pragma once

#include <C2Component.h>
#include <util/C2InterfaceHelper.h>

#include <memory>
#include <vector>

namespace ahl::codec2 {

struct DecoderKind {
    const char* name;        // c2.ahl.avc.decoder
    const char* mediaType;   // video/avc
    uint32_t kind;           // ahl_vaapi_kind
};

// the decoders this HAL has; the store lists those the VA-API helper decodes
const std::vector<DecoderKind>& decoderKinds();
std::shared_ptr<C2Component> createDecoder(const DecoderKind& kind, c2_node_id_t id,
                                           const std::shared_ptr<C2ReflectorHelper>& reflector);
std::shared_ptr<C2ComponentInterface> createDecoderInterface(const DecoderKind& kind, c2_node_id_t id,
                                                             const std::shared_ptr<C2ReflectorHelper>& reflector);

}  // namespace ahl::codec2
