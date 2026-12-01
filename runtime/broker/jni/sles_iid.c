// libOpenSLES.so of apps: libOpenSLES.so.1 (DT_NEEDED) and the interface ids that it does not know; without them the arm64 library
// (Berberis' proxy, which refers to every id of the NDK) does not load. GetInterface() answers SL_RESULT_FEATURE_UNSUPPORTED for them.
#include <stdint.h>
#define IID(n, a, b, c, d, e) static const struct { uint32_t l; uint16_t m, h, s; uint8_t node[6]; } n##_ = {a, b, c, d, e}; const void* const SL_IID_##n = &n##_;
#define NODE(...) {__VA_ARGS__}
IID(ANDROIDACOUSTICECHOCANCELLATION, 0x7b491460, 0x8d4d, 0x11e0, 0xbd61, NODE(0x00, 0x02, 0xa5, 0xd5, 0xc5, 0x1b))
IID(ANDROIDAUTOMATICGAINCONTROL, 0x0a8abfe0, 0x654c, 0x11e0, 0xba26, NODE(0x00, 0x02, 0xa5, 0xd5, 0xc5, 0x1b))
IID(ANDROIDNOISESUPPRESSION, 0x58b4b260, 0x8e06, 0x11e0, 0xaa8e, NODE(0x00, 0x02, 0xa5, 0xd5, 0xc5, 0x1b))
IID(ANDROIDBUFFERQUEUESOURCE, 0x7fc1a460, 0xeec1, 0x11df, 0xa306, NODE(0x00, 0x02, 0xa5, 0xd5, 0xc5, 0x1b))
