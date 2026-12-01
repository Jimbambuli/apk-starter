// The codecs of this system as Codec2 components (codecs/)
#pragma once
#include <C2Component.h>
#include <memory>
namespace wegc {
std::shared_ptr<C2ComponentStore> createCodecStore(bool hardware);
}
