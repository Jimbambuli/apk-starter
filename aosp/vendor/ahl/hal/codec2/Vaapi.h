// The HAL's side of the VA-API helper (protocol ahl_vaapi.h): the control socket the helper handed over at AHL_VAAPI_FD, and
// a session per component.
#pragma once

#include <cstdint>
#include <functional>
#include <mutex>
#include <vector>

#include "ahl_vaapi.h"

namespace ahl::codec2 {

// the control socket: the kinds the GPU decodes and encodes, and sessions
class VaapiControl {
public:
    static VaapiControl& get();
    uint32_t kinds() const { return mKinds; }   // bit mask (1 << ahl_vaapi_kind), 10 bit at AHL_VAAPI_10BIT, encoders at
                                                // AHL_VAAPI_ENCODES
    int32_t open(uint32_t kind, bool encoder);  // a session socket, or -errno

private:
    VaapiControl();
    std::mutex mLock;
    uint32_t mKinds = 0;
};

// one decoder or encoder of the helper. Every call answers -EPIPE once the helper is gone (the component then fails
// with C2_CORRUPTED; there is no other codec behind it).
class VaapiSession {
public:
    struct Picture { uint32_t id, width, height; uint64_t tag; bool tenBit; };
    // an encoder's input picture (the dma-buf fd, the caller's) and the encoder's settings (ahl_vaapi_msg's ENCODE fields)
    struct Input {
        int32_t fd = -1;
        uint32_t fourcc = 0, width = 0, height = 0;
        uint32_t offset[3] = {}, pitch[3] = {};
        uint32_t bitrate = 0, rate = AHL_VAAPI_RATE_VBR, gop = 0, rateNum = 30, rateDen = 1, profile = 0, qp = 0;
    };
    struct Packet { std::vector<uint8_t> data; uint64_t tag; uint32_t flags; };
    VaapiSession(uint32_t kind, bool encoder);
    ~VaapiSession();
    bool ok() const { return mSock >= 0; }
    // size bytes of data (the end of the stream with eos); the pictures that came out, in output order
    int32_t decode(const uint8_t* data, uint32_t size, uint64_t tag, bool eos, std::vector<Picture>* out);
    // picture id into the dma-buf fd (NV12, or P010 with p010: offset and pitch of Y and CbCr)
    int32_t output(const Picture& p, int32_t fd, const uint32_t offset[2], const uint32_t pitch[2], bool p010);
    void drop(const Picture& p);
    int32_t flush();
    // an encoder: picture in (none: only flags, e.g. the end of the stream) with tag and flags (AHL_VAAPI_FLAG_EOS, _SYNC);
    // the packets that came out
    int32_t encode(const Input* in, uint64_t tag, uint32_t flags, std::vector<Packet>* out);

private:
    int32_t ensureInput(uint32_t size);
    int32_t mSock = -1;
    int32_t mInput = -1;
    uint8_t* mInputMap = nullptr;
    uint32_t mInputSize = 0;
};

}  // namespace ahl::codec2
