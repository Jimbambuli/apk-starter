// Layers drawn into a buffer (Capture.cpp).
#pragma once
#include <math/vec2.h>
#include <ui/Fence.h>
#include <ui/FloatRect.h>
#include <ui/GraphicBuffer.h>

#include <vector>

namespace android::wegc {

struct Drawn {
    sp<GraphicBuffer> buffer;   // null: the color
    sp<Fence> fence;
    vec2 corner[4];             // left top, right top, left bottom, right bottom: pixels of the picture
    FloatRect clip, source;     // source: part of the buffer, 0..1
    uint32_t transform = 0;     // HAL_TRANSFORM_*
    float r = 0, g = 0, b = 0, alpha = 1;
    bool opaque = false, filter = false;
    bool operator==(const Drawn&) const = default;
};
sp<GraphicBuffer> drawLayers(const std::vector<Drawn>& layers, int32_t width, int32_t height);   // bottom to top; null: no GL

} // namespace android::wegc
