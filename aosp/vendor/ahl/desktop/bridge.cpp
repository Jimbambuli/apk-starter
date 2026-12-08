/*
 * ahl_desktop_bridge SOCKET LIBRARY: the desktop's D-Bus for the device-ART broker (AHL draft 7.1 §3: desktop bridge, a host
 * process; §5: RPC binder between it and the broker). The broker (ahl.DesktopBridge) starts it with the socket it serves for
 * it (uid system) and a token in AHL_DESKTOP_TOKEN; the bridge gets the broker's binder "ahl.desktop" from the broker's service
 * manager and attaches its own with the token. Every transaction of the broker is one operation of ahl.Dbus: a byte stream
 * and descriptors, which LIBRARY (libahl_dbusbridge, GIO) carries out; signals, name changes and calls to exported objects
 * go back as oneway transactions in the same form. The bridge ends with the broker.
 */
#define LOG_TAG "ahl_desktop_bridge"
#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <android/os/IServiceManager.h>
#include <binder/Binder.h>
#include <binder/IBinder.h>
#include <binder/Parcel.h>
#include <binder/RpcSession.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
#include <unistd.h>
#include <vector>

using namespace android;

namespace {
constexpr uint32_t kAttach = 1;   // the broker's binder: token, the bridge's binder

typedef void (*EmitFn)(uint32_t code, const uint8_t* b, uint32_t n, const int32_t* fds, uint32_t nfds);
void (*bridgeInit)(EmitFn);
void (*bridgeOp)(uint32_t, const uint8_t*, uint32_t, const int32_t*, uint32_t, uint8_t**, uint32_t*, int32_t**, uint32_t*);
sp<IBinder> broker;

status_t writeStream(Parcel* p, const uint8_t* b, uint32_t n, const int32_t* fds, uint32_t nfds) {
    std::vector<uint8_t> v(b, b + n);
    status_t st = p->writeByteVector(v);
    if (st == OK) st = p->writeInt32(static_cast<int32_t>(nfds));
    for (uint32_t i = 0; i < nfds && st == OK; i++) st = p->writeDupFileDescriptor(fds[i]);
    return st;
}

// from the GLib thread of the library: to the broker, oneway
void emit(uint32_t code, const uint8_t* b, uint32_t n, const int32_t* fds, uint32_t nfds) {
    Parcel d;
    d.markForBinder(broker);
    if (writeStream(&d, b, n, fds, nfds) != OK || broker->transact(code, d, nullptr, IBinder::FLAG_ONEWAY) != OK)
        LOG(ERROR) << "callback " << code << " not sent";
}

class Bridge : public BBinder {
    status_t onTransact(uint32_t code, const Parcel& data, Parcel* reply, uint32_t flags) override {
        (void)flags;   // only the broker reaches it: its binder lives only in this process's own session with the broker
        std::vector<uint8_t> in;
        int32_t n = 0;
        status_t st = data.readByteVector(&in);
        if (st == OK) st = data.readInt32(&n);
        if (st != OK || n < 0 || n > 64) return BAD_VALUE;
        std::vector<base::unique_fd> fds(static_cast<size_t>(n));
        std::vector<int32_t> raw;
        for (auto& f : fds) {
            if ((st = data.readUniqueFileDescriptor(&f)) != OK) return st;
            raw.push_back(f.get());
        }
        uint8_t* out = nullptr;
        int32_t* outFds = nullptr;
        uint32_t outN = 0, nOutFds = 0;
        bridgeOp(code, in.data(), static_cast<uint32_t>(in.size()), raw.data(), static_cast<uint32_t>(raw.size()), &out, &outN, &outFds, &nOutFds);
        st = writeStream(reply, out, outN, outFds, nOutFds);
        for (uint32_t i = 0; i < nOutFds; i++) close(outFds[i]);
        free(out);
        free(outFds);
        return st;
    }
};

class Ended : public IBinder::DeathRecipient {
    void binderDied(const wp<IBinder>&) override { _exit(0); }
};
}  // namespace

int main(int argc, char** argv) {
    android::base::InitLogging(argv, android::base::StderrLogger);
    const char* token = getenv("AHL_DESKTOP_TOKEN");
    if (argc != 3 || token == nullptr) { LOG(ERROR) << "usage: AHL_DESKTOP_TOKEN=T ahl_desktop_bridge SOCKET LIBRARY"; return 2; }
    unsetenv("AHL_DESKTOP_TOKEN");
    void* lib = dlopen(argv[2], RTLD_NOW);
    if (lib == nullptr) { LOG(ERROR) << dlerror(); return 1; }
    bridgeInit = reinterpret_cast<decltype(bridgeInit)>(dlsym(lib, "ahl_bridge_init"));
    bridgeOp = reinterpret_cast<decltype(bridgeOp)>(dlsym(lib, "ahl_bridge_op"));
    if (bridgeInit == nullptr || bridgeOp == nullptr) { LOG(ERROR) << "not a bridge library: " << argv[2]; return 1; }

    sp<RpcSession> session = RpcSession::make();
    session->setMaxIncomingThreads(RpcSession::kConnections);
    session->setMaxOutgoingConnections(RpcSession::kConnections);
    session->setFileDescriptorTransportMode(RpcSession::FileDescriptorTransportMode::UNIX);
    if (status_t st = session->setupUnixDomainClient(argv[1]); st != OK) {
        LOG(ERROR) << "no broker at " << argv[1] << ": " << statusToString(st);
        return 1;
    }
    sp<os::IServiceManager> sm = os::IServiceManager::asInterface(session->getRootObject());
    if (sm == nullptr || !sm->getService("ahl.desktop", &broker).isOk() || broker == nullptr) {
        LOG(ERROR) << "the broker has no ahl.desktop";
        return 1;
    }
    bridgeInit(emit);
    sp<Bridge> self = sp<Bridge>::make();
    Parcel d, r;
    d.markForBinder(broker);
    std::string t(token);
    std::vector<uint8_t> tv(t.begin(), t.end());
    if (d.writeByteVector(tv) != OK || d.writeStrongBinder(self) != OK || broker->transact(kAttach, d, &r) != OK) {
        LOG(ERROR) << "not attached";
        return 1;
    }
    sp<Ended> ended = sp<Ended>::make();
    if (broker->linkToDeath(ended) != OK) {   // as a fallback: look for it each second
        while (broker->pingBinder() == OK) sleep(1);
        return 0;
    }
    LOG(INFO) << "attached";
    for (;;) pause();
}
