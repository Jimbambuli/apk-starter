#define LOG_TAG "ahl-c2-vaapi"
#include "Vaapi.h"

#include <errno.h>
#include <log/log.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>

#include <vector>

namespace ahl::codec2 {

namespace {

int32_t sendMsg(int32_t s, const ahl_vaapi_msg& m, int32_t fd) {
    iovec io = {const_cast<ahl_vaapi_msg*>(&m), sizeof m};
    union { char buf[CMSG_SPACE(sizeof(int32_t))]; cmsghdr align; } c = {};
    msghdr h = {};
    h.msg_iov = &io;
    h.msg_iovlen = 1;
    if (fd >= 0) {
        h.msg_control = c.buf;
        h.msg_controllen = sizeof c.buf;
        cmsghdr* cm = CMSG_FIRSTHDR(&h);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int32_t));
        memcpy(CMSG_DATA(cm), &fd, sizeof(int32_t));
    }
    return sendmsg(s, &h, MSG_NOSIGNAL) == static_cast<ssize_t>(sizeof m) ? 0 : -EPIPE;
}

int32_t recvMsg(int32_t s, ahl_vaapi_msg* m, int32_t* fd) {
    iovec io = {m, sizeof *m};
    union { char buf[CMSG_SPACE(sizeof(int32_t))]; cmsghdr align; } c;
    msghdr h = {};
    h.msg_iov = &io;
    h.msg_iovlen = 1;
    h.msg_control = c.buf;
    h.msg_controllen = sizeof c.buf;
    if (fd != nullptr) *fd = -1;
    const ssize_t n = recvmsg(s, &h, MSG_CMSG_CLOEXEC);
    for (cmsghdr* cm = CMSG_FIRSTHDR(&h); cm != nullptr; cm = CMSG_NXTHDR(&h, cm)) {
        if (cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS) continue;
        int32_t got;
        memcpy(&got, CMSG_DATA(cm), sizeof(int32_t));
        if (fd != nullptr) *fd = got; else close(got);
    }
    return n == static_cast<ssize_t>(sizeof *m) ? 0 : -EPIPE;
}

}  // namespace

VaapiControl& VaapiControl::get() {
    static VaapiControl* c = new VaapiControl;
    return *c;
}

VaapiControl::VaapiControl() {
    ahl_vaapi_msg m = {};
    m.type = AHL_VAAPI_PROBE;
    if (sendMsg(AHL_VAAPI_FD, m, -1) != 0 || recvMsg(AHL_VAAPI_FD, &m, nullptr) != 0) {
        ALOGE("no VA-API helper at fd %d: no hardware decoders", AHL_VAAPI_FD);
        return;
    }
    mKinds = static_cast<uint32_t>(m.status);
    ALOGI("VA-API helper decodes mask 0x%x", mKinds);
}

int32_t VaapiControl::open(uint32_t kind) {
    std::lock_guard<std::mutex> l(mLock);
    ahl_vaapi_msg m = {};
    m.type = AHL_VAAPI_OPEN;
    m.status = static_cast<int32_t>(kind);
    int32_t fd = -1;
    int32_t r = sendMsg(AHL_VAAPI_FD, m, -1);
    if (r == 0) r = recvMsg(AHL_VAAPI_FD, &m, &fd);
    if (r == 0 && m.status < 0) r = m.status;
    if (r == 0 && fd < 0) r = -EPROTO;
    if (r != 0 && fd >= 0) close(fd);
    return r != 0 ? r : fd;
}

VaapiSession::VaapiSession(uint32_t kind) {
    const int32_t fd = VaapiControl::get().open(kind);
    if (fd < 0) ALOGE("no VA-API session for kind %u: %s", kind, strerror(-fd));
    else mSock = fd;
}

VaapiSession::~VaapiSession() {
    if (mInputMap != nullptr) munmap(mInputMap, mInputSize);
    if (mInput >= 0) close(mInput);
    if (mSock >= 0) close(mSock);
}

int32_t VaapiSession::ensureInput(uint32_t size) {
    if (size <= mInputSize) return 0;
    const uint32_t capacity = (size + (1u << 20) - 1u) & ~((1u << 20) - 1u);   // whole MiB
    const int32_t fd = memfd_create("ahl-c2-input", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, capacity) != 0) {
        if (fd >= 0) close(fd);
        return -ENOMEM;
    }
    void* map = mmap(nullptr, capacity, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (map == MAP_FAILED) {
        close(fd);
        return -ENOMEM;
    }
    if (mInputMap != nullptr) munmap(mInputMap, mInputSize);
    if (mInput >= 0) close(mInput);
    mInput = fd;
    mInputMap = static_cast<uint8_t*>(map);
    mInputSize = capacity;
    ahl_vaapi_msg m = {};
    m.type = AHL_VAAPI_INPUT;
    m.size = capacity;
    return sendMsg(mSock, m, mInput);
}

int32_t VaapiSession::decode(const uint8_t* data, uint32_t size, uint64_t tag, bool eos, std::vector<Picture>* out) {
    if (mSock < 0) return -EPIPE;
    if (int32_t r = ensureInput(size); r != 0) return r;
    if (size > 0) memcpy(mInputMap, data, size);
    ahl_vaapi_msg m = {};
    m.type = AHL_VAAPI_DECODE;
    m.size = size;
    m.tag = tag;
    m.flags = eos ? AHL_VAAPI_FLAG_EOS : 0u;
    if (int32_t r = sendMsg(mSock, m, -1); r != 0) return r;
    for (;;) {
        if (int32_t r = recvMsg(mSock, &m, nullptr); r != 0) return r;
        if (m.type == AHL_VAAPI_DONE) return m.status;
        if (m.type != AHL_VAAPI_FRAME) return -EPROTO;
        out->push_back({m.id, m.width, m.height, m.tag, (m.flags & AHL_VAAPI_FLAG_FRAME_10BIT) != 0u});
    }
}

int32_t VaapiSession::output(const Picture& p, int32_t fd, const uint32_t offset[2], const uint32_t pitch[2], bool p010) {
    if (mSock < 0) return -EPIPE;
    ahl_vaapi_msg m = {};
    m.type = AHL_VAAPI_OUTPUT;
    m.id = p.id;
    m.width = p.width;
    m.height = p.height;
    m.flags = p010 ? AHL_VAAPI_FLAG_OUTPUT_P010 : 0u;
    for (uint32_t i = 0; i < 2u; i++) {
        m.offset[i] = offset[i];
        m.pitch[i] = pitch[i];
    }
    if (int32_t r = sendMsg(mSock, m, fd); r != 0) return r;
    if (int32_t r = recvMsg(mSock, &m, nullptr); r != 0) return r;
    return m.type == AHL_VAAPI_DONE ? m.status : -EPROTO;
}

void VaapiSession::drop(const Picture& p) {
    if (mSock < 0) return;
    ahl_vaapi_msg m = {};
    m.type = AHL_VAAPI_OUTPUT;
    m.id = p.id;
    sendMsg(mSock, m, -1);
}

int32_t VaapiSession::flush() {
    if (mSock < 0) return -EPIPE;
    ahl_vaapi_msg m = {};
    m.type = AHL_VAAPI_FLUSH;
    if (int32_t r = sendMsg(mSock, m, -1); r != 0) return r;
    if (int32_t r = recvMsg(mSock, &m, nullptr); r != 0) return r;
    return m.type == AHL_VAAPI_DONE ? m.status : -EPROTO;
}

}  // namespace ahl::codec2
