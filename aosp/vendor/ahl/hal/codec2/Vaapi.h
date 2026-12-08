// The HAL's side of the VA-API helper (protocol ahl_vaapi.h): the control socket the helper handed over at AHL_VAAPI_FD, and
// a session per component.
#pragma once

#include <cstdint>
#include <functional>
#include <mutex>
#include <vector>

#include "ahl_vaapi.h"

namespace ahl::codec2 {

// the control socket: the kinds the GPU decodes, and sessions
class VaapiControl {
public:
    static VaapiControl& get();
    uint32_t kinds() const { return mKinds; }   // bit mask (1 << ahl_vaapi_kind), 10 bit at AHL_VAAPI_10BIT
    int32_t open(uint32_t kind);                // a session socket, or -errno

private:
    VaapiControl();
    std::mutex mLock;
    uint32_t mKinds = 0;
};

// one decoder of the helper. Every call answers -EPIPE once the helper is gone (the component then fails with
// C2_CORRUPTED; there is no other decoder behind it).
class VaapiSession {
public:
    struct Picture { uint32_t id, width, height; uint64_t tag; bool tenBit; };
    explicit VaapiSession(uint32_t kind);
    ~VaapiSession();
    bool ok() const { return mSock >= 0; }
    // size bytes of data (the end of the stream with eos); the pictures that came out, in output order
    int32_t decode(const uint8_t* data, uint32_t size, uint64_t tag, bool eos, std::vector<Picture>* out);
    // picture id into the dma-buf fd (NV12, or P010 with p010: offset and pitch of Y and CbCr)
    int32_t output(const Picture& p, int32_t fd, const uint32_t offset[2], const uint32_t pitch[2], bool p010);
    void drop(const Picture& p);
    int32_t flush();

private:
    int32_t ensureInput(uint32_t size);
    int32_t mSock = -1;
    int32_t mInput = -1;
    uint8_t* mInputMap = nullptr;
    uint32_t mInputSize = 0;
};

}  // namespace ahl::codec2
