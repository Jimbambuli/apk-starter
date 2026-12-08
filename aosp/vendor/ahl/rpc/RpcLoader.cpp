// JNI_OnLoad of libahl_d_rt, loaded by the broker as a process of the device build (app_process64, which has started
// AndroidRuntime): the ahl.Rpc natives
//   IBinder connect(String socketPath, int peerUid, boolean threadPool)
//       RpcSession::setupUnixDomainClient -> root object as BinderProxy, and as the process's C++ service manager; calls from the peer (broker) arrive
//       with Binder.getCallingUid() == peerUid; the session's connections: RpcSession::kConnections in both directions
//       (threadPool false: none for calls into this process)
//   boolean serve(String socketPath, IBinder root, int uid, int sandbox)
//       RpcServer::setupUnixDomainServer, root = Java Binder; listens when it returns. Every session of this socket gets the
//       (a sandbox that holds processes of several uids, checked(): each of its sockets serves only a process the
//       system zygote forked for the socket's uid, forked(), or a descendant of one; any other peer gets no root object)
//       caller identity (SO_PEERCRED pid as this process sees it, uid): the socket is bound into one app sandbox only,
//       whose user namespace uid the kernel reports as our own uid. The pid is never the app's pid in its own pid
//       namespace: every sandbox counts from 1 there, so that pid may be this process' own (ActivityManagerService
//       grants MY_PID everything) or another app's. Binders of one session handed to another are forwarded
//       (RpcSession::setForwardForeignBinders) with the original caller's uid, and with its pid as the kernel's binder
//       gives it: the one of its own pid namespace when the receiver is in the same app sandbox (sandbox, the same
//       non-zero number for the sockets of one sandbox), else 0. RPC threads are attached to the VM by libbinder (patch frameworks/native).
//   void stop(String socketPath)   ends serving: the socket is removed at once, its sessions and threads end
//   void endSessions(String socketPath, int pid)   ends the sessions of the socket whose peer is PID (as this process sees
//       it): a process' session ends with the process, also where another process holds duplicates of its descriptors
//   void setServiceManager(IBinder sm)   sm (the broker's) as the process's C++ service manager
// and android.os.ServiceManager.waitForServiceNative for a service manager in the process (serviceManagerWaitForService)
//   int innerPid(int pid)   the pid that process PID (as this process sees it) has in its own pid namespace, PID if unknown
//   String raise(int pid, int tid, int prio)   thread priority (ahl.Priority): jni/prio.c's ahl_raise, null without it
// and, once connected (an app process), the thread priority request to the broker for setpriority() of libahluid.so
// (jni/ahlprio.c): service "ahl.thread_priority" (ahl.Priority), transaction 1 (tid, niceness) -> 0 or an errno.
#include <android-base/logging.h>
#include <android/os/BnServiceManager.h>
#include <android/os/IServiceManager.h>
#include <binder/IServiceManager.h>
#include <binder/Parcel.h>
#include <binder/RpcServer.h>
#include <binder/RpcSession.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <log/log.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <chrono>
#include <condition_variable>
#include <map>
#include <mutex>
#include <optional>
#include <set>
#include <string>
#include <thread>
#include <vector>

namespace android {
// android_util_Binder.h (frameworks/base/core/jni), exported by libandroid_runtime
extern jobject javaObjectForIBinder(JNIEnv* env, const sp<IBinder>& val);
extern sp<IBinder> ibinderForJavaObject(JNIEnv* env, jobject obj);
// libs/binder/IServiceManager.cpp: the C++ service manager API on an AIDL one
extern sp<IServiceManager> getServiceManagerShimFromAidlServiceManagerForTests(const sp<os::IServiceManager>& sm);
} // namespace android

using namespace android;

namespace {
// Thread priority above what this process may set itself: asked of the broker for this thread (jni/ahlprio.c). Runs
// where setpriority() is called (in ART with its thread list locked): native binder only, nothing of the VM.
int32_t raiseByBroker(pid_t tid, int32_t prio) {
    static const sp<IBinder> service = defaultServiceManager()->checkService(String16("ahl.thread_priority"));
    if (service == nullptr) return EACCES;
    Parcel data, reply;
    data.markForBinder(service);
    data.writeInterfaceToken(String16("ahl.IThreadPriority"));
    data.writeInt32(tid);
    data.writeInt32(prio);
    if (service->transact(IBinder::FIRST_CALL_TRANSACTION, data, &reply) != OK) return EACCES;
    int32_t r = EACCES;
    return reply.readInt32(&r) == OK ? r : EACCES;
}

jobject rpcConnect(JNIEnv* env, jclass, jstring path, jint peerUid, jboolean threadPool) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    sp<RpcSession> session = RpcSession::make();
    // the connections of a process of the kernel's binder, in both directions (RpcSession::kConnections); a process
    // that takes no calls has no threads for them, as one that never starts ProcessState's thread pool
    session->setMaxIncomingThreads(threadPool ? RpcSession::kConnections : 0);
    session->setMaxOutgoingConnections(RpcSession::kConnections);
    session->setFileDescriptorTransportMode(RpcSession::FileDescriptorTransportMode::UNIX); // fds as SCM_RIGHTS
    status_t st = session->setupUnixDomainClient(p);
    env->ReleaseStringUTFChars(path, p);
    if (st != OK) { LOG(ERROR) << "setupUnixDomainClient: " << statusToString(st); return nullptr; }
    session->setCallerIdentity(0, peerUid); // peer pid is outside our pid namespace
    session->setTrustForwardedCaller(true);  // the broker forwards other apps' calls with their identity
    // every remote binder of this process comes through this session: Parcels without a target (Parcel.obtain() in
    // app-compiled AIDL proxies) are crafted for it
    Parcel::setDefaultRpcSession(session);
    sp<IBinder> root = session->getRootObject();
    // native code (libandroid, libbinder_ndk): the same service manager, as defaultServiceManager() on a device
    setDefaultServiceManager(getServiceManagerShimFromAidlServiceManagerForTests(os::IServiceManager::asInterface(root)));
    // thread priority over the broker (libahluid.so's setpriority; not there: as the kernel answers)
    if (auto set = reinterpret_cast<void (*)(int32_t (*)(pid_t, int32_t))>(dlsym(RTLD_DEFAULT, "ahl_set_raise"))) set(raiseByBroker);
    return javaObjectForIBinder(env, root);
}

// The pid a process has in its own (innermost) pid namespace, from /proc/PID/status "NSpid:" (pid as seen here first):
// apps run in their own pid namespace and know themselves by that pid (Process.myPid()).
pid_t innermostPid(pid_t pid) {
    char name[64];
    snprintf(name, sizeof name, "/proc/%d/status", pid);
    FILE* f = fopen(name, "re");
    if (f == nullptr) return pid;
    char line[256];
    pid_t r = pid;
    while (fgets(line, sizeof line, f) != nullptr) {
        if (strncmp(line, "NSpid:", 6) != 0) continue;
        char* save = nullptr;
        for (char* t = strtok_r(line + 6, " \t\n", &save); t != nullptr; t = strtok_r(nullptr, " \t\n", &save)) r = atoi(t);
        break;
    }
    fclose(f);
    return r;
}

std::mutex gServersMutex;
std::map<std::string, sp<RpcServer>> gServers;   // by socket path
std::map<pid_t, int32_t> gSandboxOfPid;          // with gServersMutex: a session's peer (pid as seen here) -> its sandbox

// A sandbox with processes of several uids (the system's packages, ahl.SystemZygote): which uid a process of it has is
// known from its fork alone, the kernel reports the sandbox's one uid for all of them (SO_PEERCRED).
std::set<int32_t> gCheckedSandboxes;             // with gServersMutex
std::map<pid_t, uid_t> gForkedUid;               // with gServersMutex: pid (as seen here) -> the uid it was forked for
std::condition_variable gForked;

pid_t parentOf(pid_t pid) {
    char name[64], line[256];
    snprintf(name, sizeof name, "/proc/%d/status", pid);
    FILE* f = fopen(name, "re");
    if (f == nullptr) return -1;
    int32_t parent = -1;
    while (fgets(line, sizeof line, f) != nullptr) if (sscanf(line, "PPid: %d", &parent) == 1) break;
    fclose(f);
    return parent;
}

// The uid pid or its nearest forked ancestor (a process an app started itself) was forked for. A process just forked
// may connect before ahl.SystemZygote has its pid: waits for the entry.
bool forkedUid(pid_t pid, uid_t* uid) {
    std::unique_lock<std::mutex> l(gServersMutex);
    return gForked.wait_for(l, std::chrono::seconds(5), [pid, uid] {
        for (pid_t p = pid; p > 1; p = parentOf(p)) {
            auto it = gForkedUid.find(p);
            if (it != gForkedUid.end()) { *uid = it->second; return true; }
        }
        return false;
    });
}

void rpcChecked(JNIEnv*, jclass, jint sandbox) {
    std::lock_guard<std::mutex> l(gServersMutex);
    gCheckedSandboxes.insert(sandbox);
}

void rpcForked(JNIEnv*, jclass, jint pid, jint uid) {
    {
        std::lock_guard<std::mutex> l(gServersMutex);
        if (uid < 0) gForkedUid.erase(pid); else gForkedUid[pid] = static_cast<uid_t>(uid);
    }
    gForked.notify_all();
}

// The process shares this process' pid namespace (a service of the main sandbox, e.g. SurfaceFlinger).
bool inOwnPidNamespace(pid_t pid) {
    char name[64];
    snprintf(name, sizeof name, "/proc/%d/ns/pid", pid);
    struct stat own, other;
    return stat("/proc/self/ns/pid", &own) == 0 && stat(name, &other) == 0 && own.st_dev == other.st_dev &&
           own.st_ino == other.st_ino;
}

// RpcSession::setForwardedPidMapper: one pid namespace per app sandbox, so a caller has a pid in the receiver's
// namespace only in the same sandbox, or when the receiver is in this process' namespace, the parent of the app
// sandboxes' (there the caller's pid is the one seen here). A pid's entry is that of the last session it opened: a
// process that reuses a pid replaces it with its first session, before it can call or be called.
pid_t forwardedPid(pid_t callerPid, pid_t receiverPid) {
    {
        std::lock_guard<std::mutex> l(gServersMutex);
        auto caller = gSandboxOfPid.find(callerPid);
        auto receiver = gSandboxOfPid.find(receiverPid);
        if (callerPid > 0 && receiverPid > 0 && caller != gSandboxOfPid.end() && receiver != gSandboxOfPid.end() &&
            receiver->second == 0 && inOwnPidNamespace(receiverPid)) {
            return callerPid;
        }
        if (caller == gSandboxOfPid.end() || receiver == gSandboxOfPid.end() || caller->second == 0 ||
            caller->second != receiver->second) {
            return 0;
        }
    }
    // an app sandbox always has a pid namespace of its own: the same pid means NSpid was not readable
    const pid_t inner = innermostPid(callerPid);
    return inner != callerPid ? inner : 0;
}

jint rpcInnerPid(JNIEnv*, jclass, jint pid) { return innermostPid(static_cast<pid_t>(pid)); }

jstring rpcRaise(JNIEnv* env, jclass, jint pid, jint tid, jint prio) {
    static const auto raise = reinterpret_cast<int32_t (*)(pid_t, pid_t, int32_t, char*, size_t)>(dlsym(RTLD_DEFAULT, "ahl_raise"));
    if (raise == nullptr) return nullptr;   // not preloaded (jni/prio.c)
    char msg[400];
    int32_t r = raise(pid, tid, prio, msg, sizeof msg);
    return env->NewStringUTF(r == 0 ? msg : (std::string("error ") + msg).c_str());
}

jboolean rpcServe(JNIEnv* env, jclass, jstring path, jobject root, jint uid, jint sandbox) {
    RpcSession::setForwardForeignBinders(true);   // binders of one app handed to another go through us (broker)
    RpcSession::setForwardedPidMapper(forwardedPid);
    const char* c = env->GetStringUTFChars(path, nullptr);
    const std::string p(c);
    env->ReleaseStringUTFChars(path, c);
    sp<RpcServer> server = RpcServer::make();
    if (status_t st = server->setupUnixDomainServer(p.c_str()); st != OK) {
        LOG(ERROR) << "setupUnixDomainServer " << p << ": " << statusToString(st);
        return JNI_FALSE;
    }
    sp<IBinder> rootBinder = ibinderForJavaObject(env, root);
    server->setMaxThreads(RpcSession::kConnections);   // per session: what its client connects (rpcConnect, libbinder's UDS service manager)
    server->setSupportedFileDescriptorTransportModes({RpcSession::FileDescriptorTransportMode::UNIX});
    server->setPerSessionRootObject([rootBinder, uid, sandbox](wp<RpcSession> weak, const void*, size_t) {
        sp<RpcSession> session = weak.promote();
        pid_t pid = 0;
        uid_t peerUid = 0;
        if (session == nullptr || !session->getCallerIdentity(&pid, &peerUid)) return sp<IBinder>(); // no peer: refuse
        bool checked;
        {
            std::lock_guard<std::mutex> l(gServersMutex);
            checked = gCheckedSandboxes.count(sandbox) != 0;
        }
        uid_t forked = 0;
        if (checked && (!forkedUid(pid, &forked) || forked != static_cast<uid_t>(uid))) {
            LOG(ERROR) << "rpc: pid " << pid << " refused at the socket of uid " << uid << ": "
                       << (forked != 0 ? "forked for uid " + std::to_string(forked) : std::string("not forked by the system zygote"));
            return sp<IBinder>();
        }
        session->setCallerIdentity(pid, uid);
        {
            std::lock_guard<std::mutex> l(gServersMutex);
            gSandboxOfPid[pid] = sandbox;
        }
        return rootBinder;
    });
    std::lock_guard<std::mutex> l(gServersMutex);
    gServers[p] = server;
    server->start();
    return JNI_TRUE;
}

JavaVM* gVm;

// This thread's JNIEnv; a native thread (libbinder's, libgui's) is attached as a daemon thread.
JNIEnv* attachedEnv() {
    JNIEnv* env = nullptr;
    if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    JavaVMAttachArgs args{JNI_VERSION_1_6, "ahl-sm-native", nullptr};
    return gVm->AttachCurrentThreadAsDaemon(&env, &args) == JNI_OK ? env : nullptr;
}

std::mutex gNotifyMutex;
std::map<std::string, std::vector<sp<os::IServiceCallback>>> gNotify;

// The broker's service manager (Broker.Sm, a Java object of this process) for the broker's own native code
// (defaultServiceManager(): libgui, libbinder_ndk, ...). Each call goes straight to the Java object, without a Parcel:
// through a Parcel (the AIDL proxy on the Java Binder) an in-process call is a kernel binder transaction, and a service
// of an RPC session (another process', e.g. SurfaceFlinger's) cannot be written into it ("Sending a socket binder over
// kernel binder is prohibited"). On a device servicemanager is a process of its own and every Parcel crosses the driver.
class InProcessServiceManager : public os::BnServiceManager {
public:
    InProcessServiceManager(JNIEnv* env, jobject sm) : mSm(env->NewGlobalRef(sm)) {
        jclass c = env->GetObjectClass(sm);
        mGetService = env->GetMethodID(c, "getService", "(Ljava/lang/String;)Landroid/os/IBinder;");
        mCheckService = env->GetMethodID(c, "checkService", "(Ljava/lang/String;)Landroid/os/IBinder;");
        mAddService = env->GetMethodID(c, "addService", "(Ljava/lang/String;Landroid/os/IBinder;ZI)V");
        mListServices = env->GetMethodID(c, "listServices", "(I)[Ljava/lang/String;");
        mIsDeclared = env->GetMethodID(c, "isDeclared", "(Ljava/lang/String;)Z");
        mGetDeclaredInstances = env->GetMethodID(c, "getDeclaredInstances", "(Ljava/lang/String;)[Ljava/lang/String;");
        mUpdatableViaApex = env->GetMethodID(c, "updatableViaApex", "(Ljava/lang/String;)Ljava/lang/String;");
        mGetUpdatableNames = env->GetMethodID(c, "getUpdatableNames", "(Ljava/lang/String;)[Ljava/lang/String;");
    }
    binder::Status getService(const std::string& name, sp<IBinder>* out) override { return binderCall(mGetService, name, out); }
    binder::Status checkService(const std::string& name, sp<IBinder>* out) override { return binderCall(mCheckService, name, out); }
    binder::Status getService2(const std::string& name, os::Service* out) override { return serviceCall(mGetService, name, out); }
    binder::Status checkService2(const std::string& name, os::Service* out) override { return serviceCall(mCheckService, name, out); }
    binder::Status addService(const std::string& name, const sp<IBinder>& service, bool allowIsolated, int32_t dumpPriority) override {
        JNIEnv* env = attachedEnv();
        jstring n = env->NewStringUTF(name.c_str());
        jobject b = javaObjectForIBinder(env, service);
        env->CallVoidMethod(mSm, mAddService, n, b, static_cast<jboolean>(allowIsolated), static_cast<jint>(dumpPriority));
        env->DeleteLocalRef(b);
        env->DeleteLocalRef(n);
        return pendingException(env);
    }
    binder::Status listServices(int32_t dumpPriority, std::vector<std::string>* out) override {
        JNIEnv* env = attachedEnv();
        return strings(env, static_cast<jobjectArray>(env->CallObjectMethod(mSm, mListServices, static_cast<jint>(dumpPriority))), out);
    }
    // The callbacks of this process' native code (libbinder's waitForService): called directly, without a Parcel, when
    // the Java service manager adds the service (rpcServiceAdded); a Parcel could not carry an RPC session's binder (above)
    binder::Status registerForNotifications(const std::string& name, const sp<os::IServiceCallback>& cb) override {
        std::lock_guard<std::mutex> l(gNotifyMutex);
        gNotify[name].push_back(cb);
        return binder::Status::ok();
    }
    binder::Status unregisterForNotifications(const std::string& name, const sp<os::IServiceCallback>& cb) override {
        std::lock_guard<std::mutex> l(gNotifyMutex);
        auto& v = gNotify[name];
        for (auto i = v.begin(); i != v.end(); ++i) {
            if (IInterface::asBinder(*i) == IInterface::asBinder(cb)) { v.erase(i); break; }
        }
        return binder::Status::ok();
    }
    binder::Status isDeclared(const std::string& name, bool* out) override {
        JNIEnv* env = attachedEnv();
        jstring n = env->NewStringUTF(name.c_str());
        *out = env->CallBooleanMethod(mSm, mIsDeclared, n);
        env->DeleteLocalRef(n);
        return pendingException(env);
    }
    binder::Status getDeclaredInstances(const std::string& iface, std::vector<std::string>* out) override {
        return stringsCall(mGetDeclaredInstances, iface, out);
    }
    binder::Status updatableViaApex(const std::string& name, std::optional<std::string>* out) override {
        JNIEnv* env = attachedEnv();
        jstring n = env->NewStringUTF(name.c_str());
        jstring r = static_cast<jstring>(env->CallObjectMethod(mSm, mUpdatableViaApex, n));
        env->DeleteLocalRef(n);
        binder::Status s = pendingException(env);
        if (r != nullptr) {
            const char* c = env->GetStringUTFChars(r, nullptr);
            *out = std::string(c);
            env->ReleaseStringUTFChars(r, c);
            env->DeleteLocalRef(r);
        } else *out = std::nullopt;
        return s;
    }
    binder::Status getUpdatableNames(const std::string& apex, std::vector<std::string>* out) override {
        return stringsCall(mGetUpdatableNames, apex, out);
    }
    // No service is reached over a network (Broker.Sm: no accessor); lazy services and their client callbacks are not
    // supported; access checks are the Java service manager's own (Broker.Sm.canFind)
    binder::Status getConnectionInfo(const std::string&, std::optional<os::ConnectionInfo>* out) override {
        *out = std::nullopt;
        return binder::Status::ok();
    }
    binder::Status registerClientCallback(const std::string&, const sp<IBinder>&, const sp<os::IClientCallback>&) override {
        return binder::Status::fromExceptionCode(binder::Status::EX_UNSUPPORTED_OPERATION);
    }
    binder::Status tryUnregisterService(const std::string&, const sp<IBinder>&) override {
        return binder::Status::fromExceptionCode(binder::Status::EX_UNSUPPORTED_OPERATION);
    }
    binder::Status getServiceDebugInfo(std::vector<os::ServiceDebugInfo>* out) override {
        out->clear();
        return binder::Status::ok();
    }
    binder::Status checkServiceAccess(const CallerContext&, const std::string&, const std::string&, bool*) override {
        return binder::Status::fromExceptionCode(binder::Status::EX_UNSUPPORTED_OPERATION);
    }

private:
    // A Java exception of the call as the status a Parcel would have carried (Parcel.writeException's codes).
    static binder::Status pendingException(JNIEnv* env) {
        jthrowable e = env->ExceptionOccurred();
        if (e == nullptr) return binder::Status::ok();
        env->ExceptionClear();
        int32_t code = binder::Status::EX_ILLEGAL_STATE;
        if (env->IsInstanceOf(e, env->FindClass("java/lang/SecurityException"))) code = binder::Status::EX_SECURITY;
        else if (env->IsInstanceOf(e, env->FindClass("java/lang/IllegalArgumentException"))) code = binder::Status::EX_ILLEGAL_ARGUMENT;
        else if (env->IsInstanceOf(e, env->FindClass("java/lang/NullPointerException"))) code = binder::Status::EX_NULL_POINTER;
        else if (env->IsInstanceOf(e, env->FindClass("java/lang/UnsupportedOperationException"))) code = binder::Status::EX_UNSUPPORTED_OPERATION;
        jstring m = static_cast<jstring>(env->CallObjectMethod(e, env->GetMethodID(env->FindClass("java/lang/Throwable"), "toString", "()Ljava/lang/String;")));
        std::string msg;
        if (m != nullptr) {
            const char* c = env->GetStringUTFChars(m, nullptr);
            msg = c;
            env->ReleaseStringUTFChars(m, c);
        }
        env->DeleteLocalRef(e);
        return binder::Status::fromExceptionCode(code, String8(msg.c_str()));
    }
    binder::Status binderCall(jmethodID m, const std::string& name, sp<IBinder>* out) {
        JNIEnv* env = attachedEnv();
        jstring n = env->NewStringUTF(name.c_str());
        jobject b = env->CallObjectMethod(mSm, m, n);
        env->DeleteLocalRef(n);
        binder::Status s = pendingException(env);
        *out = s.isOk() && b != nullptr ? ibinderForJavaObject(env, b) : nullptr;
        if (b != nullptr) env->DeleteLocalRef(b);
        return s;
    }
    binder::Status serviceCall(jmethodID m, const std::string& name, os::Service* out) {
        sp<IBinder> b;
        binder::Status s = binderCall(m, name, &b);
        os::ServiceWithMetadata w;
        w.service = b;   // null: not found, as servicemanager answers
        w.isLazyService = false;
        *out = os::Service::make<os::Service::Tag::serviceWithMetadata>(w);
        return s;
    }
    binder::Status stringsCall(jmethodID m, const std::string& arg, std::vector<std::string>* out) {
        JNIEnv* env = attachedEnv();
        jstring a = env->NewStringUTF(arg.c_str());
        jobjectArray r = static_cast<jobjectArray>(env->CallObjectMethod(mSm, m, a));
        env->DeleteLocalRef(a);
        return strings(env, r, out);
    }
    static binder::Status strings(JNIEnv* env, jobjectArray r, std::vector<std::string>* out) {
        binder::Status s = pendingException(env);
        out->clear();
        if (r == nullptr) return s;
        for (jsize i = 0; i < env->GetArrayLength(r); i++) {
            jstring e = static_cast<jstring>(env->GetObjectArrayElement(r, i));
            const char* c = env->GetStringUTFChars(e, nullptr);
            out->emplace_back(c);
            env->ReleaseStringUTFChars(e, c);
            env->DeleteLocalRef(e);
        }
        env->DeleteLocalRef(r);
        return s;
    }
    const jobject mSm;
    jmethodID mGetService, mCheckService, mAddService, mListServices, mIsDeclared, mGetDeclaredInstances, mUpdatableViaApex,
            mGetUpdatableNames;
};

// The broker's own native code (android.os.ServiceManager.waitForService, libbinder_ndk, libgui) reaches its service
// manager (Broker.Sm, a Java object) as defaultServiceManager(), as native code on a device reaches servicemanager.
bool gServiceManagerInProcess = false;
void rpcSetServiceManager(JNIEnv* env, jclass, jobject sm) {
    gServiceManagerInProcess = true;
    setDefaultServiceManager(getServiceManagerShimFromAidlServiceManagerForTests(sp<InProcessServiceManager>::make(env, sm)));
}

// The Java service manager has added a service: the native callbacks registered for its name
void rpcServiceAdded(JNIEnv* env, jclass, jstring name, jobject service) {
    const char* c = env->GetStringUTFChars(name, nullptr);
    const std::string n(c);
    env->ReleaseStringUTFChars(name, c);
    std::vector<sp<os::IServiceCallback>> cbs;
    {
        std::lock_guard<std::mutex> l(gNotifyMutex);
        auto i = gNotify.find(n);
        if (i != gNotify.end()) cbs = i->second;
    }
    if (cbs.empty()) return;
    const sp<IBinder> b = ibinderForJavaObject(env, service);
    for (const auto& cb : cbs) (void)cb->onRegistration(n, b);
}

// android.os.ServiceManager.waitForServiceNative as frameworks/base/core/jni/android_os_ServiceManager.cpp has it: the
// wait on defaultServiceManager().
// In the broker the service manager is a Java object of the same process: the native wait would pass the service as a
// binder of an RPC session through an in-process (kernel binder) Parcel, which libbinder refuses ("Sending a socket binder
// over kernel binder is prohibited"). There the wait asks the Java service manager itself, as often as libbinder's wait
// asks again (and starts a declared HAL: ServiceManager.checkService -> Broker.Sm).
jobject serviceManagerWaitForService(JNIEnv* env, jclass clazz, jstring name) {
    if (gServiceManagerInProcess) {
        const jmethodID check = env->GetStaticMethodID(clazz, "checkService", "(Ljava/lang/String;)Landroid/os/IBinder;");
        for (uint32_t i = 0;; i++) {
            jobject b = env->CallStaticObjectMethod(clazz, check, name);
            if (env->ExceptionCheck() || b != nullptr) return b;
            usleep(i < 10 ? 10000 : 100000);   // 10 ms at first, then 100 ms
        }
    }
    const char* c = env->GetStringUTFChars(name, nullptr);
    const String16 n(c);
    env->ReleaseStringUTFChars(name, c);
    sp<IBinder> service = defaultServiceManager()->waitForService(n);
    return service == nullptr ? nullptr : javaObjectForIBinder(env, service);
}

void rpcStop(JNIEnv* env, jclass, jstring path) {
    const char* c = env->GetStringUTFChars(path, nullptr);
    const std::string p(c);
    env->ReleaseStringUTFChars(path, c);
    std::lock_guard<std::mutex> l(gServersMutex);
    auto it = gServers.find(p);
    if (it == gServers.end()) return;
    unlink(p.c_str());
    std::thread([server = it->second] { server->shutdown(); }).detach();   // waits for its sessions' threads
    gServers.erase(it);
}

void rpcEndSessions(JNIEnv* env, jclass, jstring path, jint pid) {
    const char* c = env->GetStringUTFChars(path, nullptr);
    const std::string p(c);
    env->ReleaseStringUTFChars(path, c);
    sp<RpcServer> server;
    {
        std::lock_guard<std::mutex> l(gServersMutex);
        auto it = gServers.find(p);
        if (it == gServers.end()) return;
        server = it->second;
    }
    for (const sp<RpcSession>& session : server->listSessions()) {
        pid_t peer = 0;
        uid_t uid = 0;
        if (session->getCallerIdentity(&peer, &uid) && peer == static_cast<pid_t>(pid)) (void)session->shutdownAndWait(false);
    }
}

const JNINativeMethod gRpc[] = {
        {"connect", "(Ljava/lang/String;IZ)Landroid/os/IBinder;", (void*)rpcConnect},
        {"serve", "(Ljava/lang/String;Landroid/os/IBinder;II)Z", (void*)rpcServe},
        {"stop", "(Ljava/lang/String;)V", (void*)rpcStop},
        {"checked", "(I)V", (void*)rpcChecked},
        {"forked", "(II)V", (void*)rpcForked},
        {"endSessions", "(Ljava/lang/String;I)V", (void*)rpcEndSessions},
        {"setServiceManager", "(Landroid/os/IBinder;)V", (void*)rpcSetServiceManager},
        {"serviceAdded", "(Ljava/lang/String;Landroid/os/IBinder;)V", (void*)rpcServiceAdded},
        {"innerPid", "(I)I", (void*)rpcInnerPid},
        {"raise", "(III)Ljava/lang/String;", (void*)rpcRaise},
};
const JNINativeMethod gServiceManager[] = {
        {"waitForServiceNative", "(Ljava/lang/String;)Landroid/os/IBinder;", (void*)serviceManagerWaitForService},
};
} // namespace

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    gVm = vm;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    if (env->RegisterNatives(env->FindClass("ahl/Rpc"), gRpc, sizeof gRpc / sizeof gRpc[0]) != 0) return JNI_ERR;
    if (env->RegisterNatives(env->FindClass("android/os/ServiceManager"), gServiceManager, 1) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
