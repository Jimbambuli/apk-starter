/*
 * A session of RPC binder with its default connections, server and client in this process. The client sends a oneway
 * call whose handler waits (HOLD), then in turn a numbered oneway call (NOTE) and a call with a reply (COUNT), more often
 * than the session has connections. Every COUNT has to be answered while HOLD is still held; after RELEASE the notes
 * arrive, all of them and in their order.
 * exit 0 if that holds; the longest COUNT and the counts on stdout.
 */
#include <binder/Binder.h>
#include <binder/Parcel.h>
#include <binder/RpcServer.h>
#include <binder/RpcSession.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>

using namespace android;
using namespace std::chrono_literals;

namespace {
enum : uint32_t { HOLD = IBinder::FIRST_CALL_TRANSACTION, NOTE, COUNT, RELEASE };
constexpr auto kHold = 10s;         // HOLD's handler waits for RELEASE at most that long
constexpr size_t kConnections = 10;  // the server's threads: as many as a session connects to by default
constexpr int32_t kRounds = 32;     // more than the session has connections
constexpr int64_t kAtOnceMs = 1000; // a COUNT answered "at once": far below kHold

class Service : public BBinder {
    status_t onTransact(uint32_t code, const Parcel& data, Parcel* reply, uint32_t flags) override {
        std::unique_lock l(mLock);
        switch (code) {
            case HOLD:
                mHeld = true;
                mCv.wait_for(l, kHold, [&] { return mReleased; });
                mHeld = false;
                return OK;
            case NOTE:
                if (data.readInt32() != mNotes) mOrdered = false;
                ++mNotes;
                return OK;
            case COUNT:
                reply->writeBool(mHeld);
                reply->writeInt32(mNotes);
                reply->writeBool(mOrdered);
                return OK;
            case RELEASE:
                mReleased = true;
                mCv.notify_all();
                return OK;
            default:
                return BBinder::onTransact(code, data, reply, flags);
        }
    }

    std::mutex mLock;
    std::condition_variable mCv;
    bool mHeld = false;      // HOLD's handler is waiting
    bool mReleased = false;
    int32_t mNotes = 0;      // the notes handled
    bool mOrdered = true;    // each with the number of its turn
};

struct Counts {
    bool held = false;
    int32_t notes = 0;
    bool ordered = false;
};

bool count(const sp<IBinder>& service, Counts* c) {
    Parcel data, reply;
    data.markForBinder(service);
    return service->transact(COUNT, data, &reply) == OK && reply.readBool(&c->held) == OK &&
            reply.readInt32(&c->notes) == OK && reply.readBool(&c->ordered) == OK;
}

bool send(const sp<IBinder>& service, uint32_t code, int32_t number, uint32_t flags) {
    Parcel data, reply;
    data.markForBinder(service);
    data.writeInt32(number);
    return service->transact(code, data, &reply, flags) == OK;
}

int64_t msSince(std::chrono::steady_clock::time_point t) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t).count();
}
}  // namespace

int main() {
    char dir[] = "/tmp/ahl-rpconeway.XXXXXX";
    if (mkdtemp(dir) == nullptr) { perror("mkdtemp"); return 1; }
    const std::string path = std::string(dir) + "/s";

    sp<RpcServer> server = RpcServer::make();
    server->setRootObject(sp<Service>::make());
    server->setMaxThreads(kConnections);
    if (status_t st = server->setupUnixDomainServer(path.c_str()); st != OK) {
        printf("rpconeway: server: %s\n", statusToString(st).c_str());
        return 1;
    }
    server->start();
    sp<RpcSession> session = RpcSession::make();
    if (status_t st = session->setupUnixDomainClient(path.c_str()); st != OK) {
        printf("rpconeway: client: %s\n", statusToString(st).c_str());
        return 1;
    }
    const sp<IBinder> service = session->getRootObject();

    bool ok = service != nullptr && send(service, HOLD, 0, IBinder::FLAG_ONEWAY);
    Counts c;
    for (int32_t i = 0; ok && i < 500 && !c.held; ++i) {   // up to 5 s for HOLD's handler to begin
        ok = count(service, &c);
        if (!c.held) std::this_thread::sleep_for(10ms);
    }
    ok = ok && c.held;
    int64_t longest = 0;
    bool heldThroughout = ok;
    for (int32_t i = 0; ok && i < kRounds; ++i) {
        const auto t = std::chrono::steady_clock::now();
        ok = send(service, NOTE, i, IBinder::FLAG_ONEWAY) && count(service, &c);
        longest = std::max(longest, msSince(t));
        heldThroughout = heldThroughout && c.held;
    }
    ok = ok && send(service, RELEASE, 0, 0);
    for (int32_t i = 0; ok && i < 500 && c.notes < kRounds; ++i) {   // up to 5 s for the notes behind HOLD
        std::this_thread::sleep_for(10ms);
        ok = count(service, &c);
    }
    printf("rpconeway: %d calls with a reply beside a held oneway call, the longest %lld ms (held throughout: %s); "
           "%d of %d notes, %s\n",
           kRounds, static_cast<long long>(longest), heldThroughout ? "yes" : "no", c.notes, kRounds,
           c.ordered ? "in order" : "out of order");
    (void)session->shutdownAndWait(true);
    (void)server->shutdown();
    unlink(path.c_str());
    rmdir(dir);
    return ok && heldThroughout && longest < kAtOnceMs && c.notes == kRounds && c.ordered ? 0 : 1;
}
