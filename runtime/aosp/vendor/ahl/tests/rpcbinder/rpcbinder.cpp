/*
 * Sessions of RPC binder as AHL's processes set them up (RpcSession::kConnections in each direction), server and client
 * in this process.
 *
 * oneway: the client sends a oneway call whose handler waits (HOLD), then in turn a numbered oneway call (NOTE) and a
 * call with a reply (COUNT), more often than the session has connections. Every COUNT has to be answered while HOLD is
 * still held; after RELEASE the notes arrive, all of them and in their order.
 *
 * nested: the server calls the client's callback (CALLBACK, with a reply), whose handler calls the server again (WAIT,
 * nested on the calling thread) and waits there. Meanwhile another thread of the server calls the client with a reply
 * and oneway (PING): both have to be taken. The same with a single incoming thread, as a session without the rule: the
 * second call has to wait, which shows that the case tells the difference.
 *
 * hand-written: a proxy written by hand for the kernel's binder fills its Parcel without naming the target
 * (Parcel::markForBinder). Such a call (ECHO: interface token, a number, and with objects their length as a parcelable
 * writes it before its fields, a binder of this process, the target's own proxy, a file descriptor and the number
 * again) has to arrive as it was written
 *   - with objects, when the Parcel was made for the process's session (Parcel::setDefaultRpcSession, as the world's
 *     processes have it once they reached their service manager);
 *   - with objects, when it was made for another session: written again for the target's
 *     (aosp/patches/frameworks-native-0027). A proxy of that other session in it does not get into the target's
 *     session: the call is refused, as from a proxy that marks its Parcel;
 *   - without objects, when it has the kernel's format (made before the process knew that it has no kernel binder).
 * A Parcel of the kernel's format with objects is refused, as it was. And what the writing again costs: the time of a
 * call whose Parcel is marked for the target against one that is written again (CPU time of the calling thread).
 *
 * without session: a process without the kernel's binder that has no default session (the broker: one session per
 * process of the world) makes its Parcels in the RPC format for no session (aosp/patches/frameworks-native-0028). Such
 * a Parcel with the same objects
 *   - is read back and appended in the process with the binders that were written;
 *   - arrives as written at two sessions and at the first again (each is sent a copy with its own addresses);
 *   - arrives after it was appended to another Parcel;
 *   - carries the target's own proxy back to it, and no proxy of another session into the target's session, unless the
 *     process forwards (RpcSession::setForwardForeignBinders): then the target reaches the other session's service
 *     through what it got.
 * And the time of a call whose Parcel is marked for the target against one of no session.
 *
 * The program has to run where there is no /dev/binder, as the world's processes do.
 *
 * exit 0 if all of that holds; one line per case on stdout.
 */
#include <binder/Binder.h>
#include <binder/Parcel.h>
#include <binder/ProcessState.h>
#include <binder/RpcServer.h>
#include <binder/RpcSession.h>

#include <android-base/unique_fd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <thread>
#include <time.h>
#include <unistd.h>

using namespace android;
using namespace std::chrono_literals;

namespace {
enum : uint32_t { HOLD = IBinder::FIRST_CALL_TRANSACTION, NOTE, COUNT, RELEASE, SET_CALLBACK, WAIT, ECHO };   // the service
enum : uint32_t { CALLBACK = IBinder::FIRST_CALL_TRANSACTION, PING };                                   // the client's callback
constexpr auto kHold = 10s;         // a waiting handler waits for its release at most that long
constexpr int32_t kRounds = 64;     // more than the session has connections
constexpr int64_t kAtOnceMs = 1000; // answered "at once": far below kHold
constexpr int32_t kNumber = 7;      // ECHO's number
const String16 kInterface("ahl.tests.IRpcBinder");

bool send(const sp<IBinder>& binder, uint32_t code, int32_t number, uint32_t flags);

class Service : public BBinder {
  public:
    sp<IBinder> callback() {
        std::lock_guard l(mLock);
        return mCallback;
    }
    bool waiting() {
        std::lock_guard l(mLock);
        return mWaiting;
    }
    void release() {
        std::lock_guard l(mLock);
        mReleased = true;
        mCv.notify_all();
    }

  private:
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
            case SET_CALLBACK:
                mCallback = data.readStrongBinder();
                return OK;
            case WAIT:
                mWaiting = true;
                mCv.wait_for(l, kHold, [&] { return mReleased; });
                mWaiting = false;
                return OK;
            case ECHO: {   // what arrived: the number; with objects whether the callback took a call, the second binder
                           // is this service, the descriptor's byte could be read, the length led to the closing number
                l.unlock();
                if (!data.enforceInterface(kInterface)) return BAD_TYPE;
                reply->writeInt32(data.readInt32());
                if (!data.readBool()) return OK;
                const size_t start = data.dataPosition();
                const int32_t size = data.readInt32();
                const sp<IBinder> callback = data.readStrongBinder();
                const sp<IBinder> self = data.readStrongBinder();
                const int fd = data.readFileDescriptor();   // the Parcel's
                const bool sized = size > 0 && data.dataPosition() == start + static_cast<size_t>(size) && data.readInt32() == kNumber;
                char c = 0;
                reply->writeBool(callback != nullptr && send(callback, PING, 0, 0));
                reply->writeBool(self.get() == this);
                reply->writeBool(fd >= 0 && read(fd, &c, 1) == 1 && c == 'x');
                reply->writeBool(sized);
                return OK;
            }
            default:
                return BBinder::onTransact(code, data, reply, flags);
        }
    }

    std::mutex mLock;
    std::condition_variable mCv;
    bool mHeld = false;      // HOLD's handler is waiting
    bool mWaiting = false;   // WAIT's handler is waiting
    bool mReleased = false;
    int32_t mNotes = 0;      // the notes handled
    bool mOrdered = true;    // each with the number of its turn
    sp<IBinder> mCallback;
};

// the client's callback: CALLBACK calls the service again and returns when that call does
class Callback : public BBinder {
  public:
    explicit Callback(const sp<IBinder>& service) : mService(service) {}

  private:
    status_t onTransact(uint32_t code, const Parcel& data, Parcel* reply, uint32_t flags) override {
        switch (code) {
            case CALLBACK: {
                Parcel again, answer;
                again.markForBinder(mService);
                return mService->transact(WAIT, again, &answer);
            }
            case PING:
                return OK;
            default:
                return BBinder::onTransact(code, data, reply, flags);
        }
    }

    const sp<IBinder> mService;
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

bool send(const sp<IBinder>& binder, uint32_t code, int32_t number, uint32_t flags) {
    Parcel data, reply;
    data.markForBinder(binder);
    data.writeInt32(number);
    return binder->transact(code, data, &reply, flags) == OK;
}

int64_t msSince(std::chrono::steady_clock::time_point t) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t).count();
}

// a server with a new service on a socket of its own, and a client's session to it with incomingThreads
struct Pair {
    sp<Service> service = sp<Service>::make();
    sp<RpcServer> server = RpcServer::make();
    sp<RpcSession> session = RpcSession::make();
    sp<IBinder> remote;   // the service as the client has it
    std::string path;
    bool connected = false;

    bool connect(const std::string& dir, const char* name, size_t incomingThreads) {
        path = dir + "/" + name;
        server->setRootObject(service);
        server->setMaxThreads(RpcSession::kConnections);
        server->setSupportedFileDescriptorTransportModes({RpcSession::FileDescriptorTransportMode::UNIX});
        if (server->setupUnixDomainServer(path.c_str()) != OK) return false;
        server->start();
        session->setMaxIncomingThreads(incomingThreads);
        session->setMaxOutgoingConnections(RpcSession::kConnections);
        session->setFileDescriptorTransportMode(RpcSession::FileDescriptorTransportMode::UNIX);
        if (session->setupUnixDomainClient(path.c_str()) != OK) return false;
        connected = true;
        remote = session->getRootObject();
        return remote != nullptr;
    }
    ~Pair() {
        if (connected) (void)session->shutdownAndWait(true);
        (void)server->shutdown();
        unlink(path.c_str());
    }
};

bool oneway(const std::string& dir) {
    Pair p;
    bool ok = p.connect(dir, "oneway", RpcSession::kConnections) && send(p.remote, HOLD, 0, IBinder::FLAG_ONEWAY);
    Counts c;
    for (int32_t i = 0; ok && i < 500 && !c.held; ++i) {   // up to 5 s for HOLD's handler to begin
        ok = count(p.remote, &c);
        if (!c.held) std::this_thread::sleep_for(10ms);
    }
    ok = ok && c.held;
    int64_t longest = 0;
    bool heldThroughout = ok;
    for (int32_t i = 0; ok && i < kRounds; ++i) {
        const auto t = std::chrono::steady_clock::now();
        ok = send(p.remote, NOTE, i, IBinder::FLAG_ONEWAY) && count(p.remote, &c);
        longest = std::max(longest, msSince(t));
        heldThroughout = heldThroughout && c.held;
    }
    ok = ok && send(p.remote, RELEASE, 0, 0);
    for (int32_t i = 0; ok && i < 500 && c.notes < kRounds; ++i) {   // up to 5 s for the notes behind HOLD
        std::this_thread::sleep_for(10ms);
        ok = count(p.remote, &c);
    }
    printf("rpcbinder oneway: %d calls with a reply beside a held oneway call, the longest %lld ms (held throughout: %s); "
           "%d of %d notes, %s\n",
           kRounds, static_cast<long long>(longest), heldThroughout ? "yes" : "no", c.notes, kRounds,
           c.ordered ? "in order" : "out of order");
    return ok && heldThroughout && longest < kAtOnceMs && c.notes == kRounds && c.ordered;
}

// true: the client took a call with a reply and a oneway call while one of its threads was in CALLBACK
bool nested(const std::string& dir, const char* name, size_t incomingThreads) {
    Pair p;
    if (!p.connect(dir, name, incomingThreads)) return false;
    {
        Parcel data, reply;
        data.markForBinder(p.remote);
        data.writeStrongBinder(sp<Callback>::make(p.remote));
        if (p.remote->transact(SET_CALLBACK, data, &reply) != OK) return false;
    }
    const sp<IBinder> callback = p.service->callback();   // the callback as the server has it
    if (callback == nullptr) return false;
    std::thread first([&] { send(callback, CALLBACK, 0, 0); });
    for (int32_t i = 0; i < 500 && !p.service->waiting(); ++i) std::this_thread::sleep_for(10ms);
    const bool waiting = p.service->waiting();
    std::atomic<bool> taken = false;
    std::thread second([&] { taken = send(callback, PING, 0, 0) && send(callback, PING, 0, IBinder::FLAG_ONEWAY); });
    const auto t = std::chrono::steady_clock::now();
    while (!taken && msSince(t) < kAtOnceMs) std::this_thread::sleep_for(10ms);
    const bool atOnce = taken;
    p.service->release();
    first.join();
    second.join();
    printf("rpcbinder nested: %zu incoming threads, one in a callback that calls back (%s): further calls %s\n",
           incomingThreads, waiting ? "waiting there" : "not reached", atOnce ? "taken at once" : "not taken until it returned");
    return waiting && atOnce;
}

// a pipe with `bytes` bytes to read
struct Pipe {
    android::base::unique_fd in, out;
    bool make(size_t bytes) {
        int fds[2];
        if (pipe2(fds, O_CLOEXEC) != 0) return false;
        in.reset(fds[0]);
        out.reset(fds[1]);
        const std::string x(bytes, 'x');
        return write(out.get(), x.data(), x.size()) == static_cast<ssize_t>(x.size());
    }
};

// ECHO's Parcel as a hand-written proxy fills it: not marked for a target. With objects: their length up to the closing
// number, `callback` (a binder of this process), `proxy` (the service's own, or none) and the descriptor `fd`.
bool fill(Parcel* data, bool objects, const sp<IBinder>& callback, const sp<IBinder>& proxy, int fd) {
    if (data->writeInterfaceToken(kInterface) != OK || data->writeInt32(kNumber) != OK || data->writeBool(objects) != OK) return false;
    if (!objects) return true;
    const size_t start = data->dataPosition();
    if (data->writeInt32(0) != OK || data->writeStrongBinder(callback) != OK || data->writeStrongBinder(proxy) != OK ||
        data->writeDupFileDescriptor(fd) != OK) {
        return false;
    }
    const size_t end = data->dataPosition();
    data->setDataPosition(start);
    if (data->writeInt32(static_cast<int32_t>(end - start)) != OK) return false;
    data->setDataPosition(end);
    return data->writeInt32(kNumber) == OK;
}

// true: ECHO with `data` arrived at the service as fill wrote it; self: with the service's own proxy
bool arrived(const sp<IBinder>& service, const Parcel& data, bool objects, bool self) {
    Parcel reply;
    if (service->transact(ECHO, data, &reply) != OK) return false;
    int32_t number = 0;
    bool called = false, same = false, byte = false, sized = false;
    if (reply.readInt32(&number) != OK || number != kNumber) return false;
    if (!objects) return true;
    return reply.readBool(&called) == OK && reply.readBool(&same) == OK && reply.readBool(&byte) == OK &&
            reply.readBool(&sized) == OK && called && same == self && byte && sized;
}

// a new Parcel with objects, `proxy` among them, sent to the service
bool echo(const sp<IBinder>& service, const sp<IBinder>& proxy) {
    Pipe pipe;
    Parcel data;
    return pipe.make(1) && fill(&data, true, sp<Callback>::make(nullptr), proxy, pipe.in.get()) &&
            arrived(service, data, true, proxy != nullptr);
}

// this thread's CPU time so far in ns
int64_t threadCpuNs() {
    timespec t = {};
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t);
    return static_cast<int64_t>(t.tv_sec) * 1000000000 + t.tv_nsec;
}

// the mean CPU time in ns that the calling thread spends on a call SET_CALLBACK (with a binder) or COUNT (without), from
// the making of its Parcel to the reply (what the machine does besides does not count); marked: the Parcel is marked for
// the service
int64_t callNs(const sp<IBinder>& service, bool marked, bool withBinder) {
    constexpr int32_t kCalls = 2000;
    const sp<IBinder> local = sp<BBinder>::make();
    const int64_t t = threadCpuNs();
    for (int32_t i = 0; i < kCalls; ++i) {
        Parcel data, reply;
        if (marked) data.markForBinder(service);
        if (withBinder) {
            data.writeStrongBinder(local);
        } else {
            data.writeInt32(i);
        }
        if (service->transact(withBinder ? SET_CALLBACK : COUNT, data, &reply) != OK) return -1;
    }
    return (threadCpuNs() - t) / kCalls;
}

// early, earlyObjects: ECHO's Parcels in the kernel's format, without and with objects
bool handWritten(const std::string& dir, const Parcel& early, const Parcel& earlyObjects) {
    Pair p, q;
    if (!p.connect(dir, "hand", RpcSession::kConnections) || !q.connect(dir, "other", RpcSession::kConnections)) return false;
    const bool kernelPlain = arrived(p.remote, early, false, false);
    const bool kernelObjectsRefused = !arrived(p.remote, earlyObjects, true, false);
    Parcel::setDefaultRpcSession(p.session);
    const bool own = echo(p.remote, p.remote);
    Parcel::setDefaultRpcSession(q.session);
    const bool other = echo(p.remote, nullptr);
    Parcel foreign, reply;   // made for q's session, with q's proxy: not to p's service
    const bool refused = foreign.writeStrongBinder(q.remote) == OK && p.remote->transact(SET_CALLBACK, foreign, &reply) != OK &&
            p.service->callback() == nullptr;
    const int64_t binderMarked = callNs(p.remote, true, true), binderOther = callNs(p.remote, false, true);
    Parcel::setDefaultRpcSession(nullptr);
    printf("rpcbinder hand-written: unmarked Parcels: made for the process's session, with objects: %s; made for another "
           "session, with objects: %s; a proxy of that session in it: %s; the kernel's format without objects: %s; with "
           "objects: %s\n",
           own ? "arrived" : "failed", other ? "arrived" : "failed", refused ? "refused" : "not refused",
           kernelPlain ? "arrived" : "failed", kernelObjectsRefused ? "refused" : "not refused");
    printf("rpcbinder cost: the caller's CPU time in ns per call, Parcel marked / made for another session: with a binder %lld / %lld\n",
           static_cast<long long>(binderMarked), static_cast<long long>(binderOther));
    return own && other && refused && kernelPlain && kernelObjectsRefused && binderMarked > 0 && binderOther > 0;
}

bool withoutSession(const std::string& dir) {
    Pair q, p;   // p ends first: what it was sent (the forwarder to q's service) goes before q does
    if (!p.connect(dir, "first", RpcSession::kConnections) || !q.connect(dir, "second", RpcSession::kConnections)) return false;
    const sp<IBinder> callback = sp<Callback>::make(nullptr);
    Pipe pipe;
    if (!pipe.make(4)) return false;

    // in the process: what was written is read, also from a Parcel it was appended to
    Parcel local, copy;
    bool binders = false;
    const bool written = local.writeInt32(kNumber) == OK && local.writeStrongBinder(callback) == OK &&
            local.writeStrongBinder(q.remote) == OK && local.writeStrongBinder(nullptr) == OK &&
            local.writeDupFileDescriptor(pipe.in.get()) == OK && copy.writeInt32(1) == OK &&
            copy.appendFrom(&local, 0, local.dataSize()) == OK;
    copy.setDataPosition(0);
    const bool readBack = written && copy.readInt32() == 1 && copy.readInt32() == kNumber && copy.readStrongBinder() == callback && copy.readStrongBinder() == q.remote &&
            copy.readStrongBinder() == nullptr && copy.readFileDescriptor() >= 0 && copy.hasFileDescriptors() &&
            copy.hasBinders(&binders) == OK && binders;

    Parcel data, appended;
    if (!fill(&data, true, callback, nullptr, pipe.in.get())) return false;
    const bool first = arrived(p.remote, data, true, false);
    const bool second = arrived(q.remote, data, true, false);
    const bool again = arrived(p.remote, data, true, false);
    const bool afterAppend = appended.appendFrom(&data, 0, data.dataSize()) == OK && arrived(q.remote, appended, true, false);
    const bool own = echo(p.remote, p.remote);

    Parcel foreign, forwarded, reply;   // q's proxy to p's service
    const bool refused = foreign.writeStrongBinder(q.remote) == OK && p.remote->transact(SET_CALLBACK, foreign, &reply) != OK &&
            p.service->callback() == nullptr;
    RpcSession::setForwardForeignBinders(true);
    Counts c;
    const bool reaches = send(q.remote, NOTE, 0, 0) && forwarded.writeStrongBinder(q.remote) == OK &&
            p.remote->transact(SET_CALLBACK, forwarded, &reply) == OK && p.service->callback() != nullptr &&
            count(p.service->callback(), &c) && c.notes == 1;   // q's service has a note, p's has none
    RpcSession::setForwardForeignBinders(false);

    const int64_t plainMarked = callNs(q.remote, true, false), plainNone = callNs(q.remote, false, false);
    const int64_t binderMarked = callNs(q.remote, true, true), binderNone = callNs(q.remote, false, true);
    printf("rpcbinder without session: Parcels of no session (binders, a file descriptor, their length before them): read "
           "back and appended in the process: %s; sent to two sessions and to the first again: %s, %s, %s; appended to "
           "another Parcel and sent: %s; the target's own proxy in it: %s; a proxy of the other session in it: %s; from a "
           "process that forwards: %s\n",
           readBack ? "as written" : "failed", first ? "arrived" : "failed", second ? "arrived" : "failed",
           again ? "arrived" : "failed", afterAppend ? "arrived" : "failed", own ? "arrived" : "failed",
           refused ? "refused" : "not refused", reaches ? "the target reaches that session's service" : "failed");
    printf("rpcbinder cost: the caller's CPU time in ns per call, Parcel marked / of no session: without objects %lld / %lld, with a binder %lld / %lld\n",
           static_cast<long long>(plainMarked), static_cast<long long>(plainNone), static_cast<long long>(binderMarked),
           static_cast<long long>(binderNone));
    return readBack && first && second && again && afterAppend && own && refused && reaches && plainMarked > 0 &&
            plainNone > 0 && binderMarked > 0 && binderNone > 0;
}
}  // namespace

int main() {
    // Made before the process knows that it has no kernel binder (ProcessState, with the first interface token): Parcels of
    // the kernel's format. Every Parcel made afterwards has the RPC format.
    Parcel early, earlyObjects, later;
    Pipe pipe;
    if (!pipe.make(1) || !fill(&early, false, nullptr, nullptr, -1) ||
        !fill(&earlyObjects, true, sp<Callback>::make(nullptr), nullptr, pipe.in.get())) {
        return 1;
    }
    later.freeData();
    if (early.isForRpc() || earlyObjects.isForRpc() || ProcessState::self() == nullptr || !later.isForRpc()) {
        printf("rpcbinder: this process has the kernel's binder (/dev/binder): not the world's case\n");
        return 1;
    }
    char dir[] = "/tmp/ahl-rpcbinder.XXXXXX";
    if (mkdtemp(dir) == nullptr) { perror("mkdtemp"); return 1; }
    const bool onewayOk = oneway(dir);
    const bool nestedOk = nested(dir, "nested", RpcSession::kConnections);
    const bool single = nested(dir, "single", 1);   // tells the difference: one incoming thread does not take them
    const bool handWrittenOk = handWritten(dir, early, earlyObjects);
    const bool withoutSessionOk = withoutSession(dir);
    rmdir(dir);
    return onewayOk && nestedOk && !single && handWrittenOk && withoutSessionOk ? 0 : 1;
}
