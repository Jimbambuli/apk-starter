// The hardware encoders of AHL's Codec2 HAL (Encoder.cpp)
#pragma once

#include <C2Component.h>
#include <C2Config.h>
#include <util/C2InterfaceHelper.h>

#include <memory>
#include <vector>

namespace ahl::codec2 {

struct EncoderKind {
    const char* name;        // c2.ahl.avc.encoder
    const char* mediaType;   // video/avc
    uint32_t kind;           // ahl_vaapi_kind
    // the profiles and levels the component offers, the first of each the default, as AOSP's software encoder of the type
    // (c2.android.*.encoder) has them, with H.264's High profile, which VA-API encodes as well
    std::vector<C2Config::profile_t> profiles;
    std::vector<C2Config::level_t> levels;
};

// the encoders this HAL has; the store lists those the VA-API helper encodes
const std::vector<EncoderKind>& encoderKinds();
std::shared_ptr<C2Component> createEncoder(const EncoderKind& kind, c2_node_id_t id,
                                           const std::shared_ptr<C2ReflectorHelper>& reflector);
std::shared_ptr<C2ComponentInterface> createEncoderInterface(const EncoderKind& kind, c2_node_id_t id,
                                                             const std::shared_ptr<C2ReflectorHelper>& reflector);

}  // namespace ahl::codec2
