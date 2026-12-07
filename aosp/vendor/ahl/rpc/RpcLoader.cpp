// JNI_OnLoad of libahl_d_rt: AndroidRuntime start like libahl_a3_rt's loader (callback ahl.D.setSystemProperties()),
// plus ahl.Rpc natives:
//   IBinder connect(String socketPath, int peerUid, int incomingThreads)
//       RpcSession::setupUnixDomainClient -> root object as BinderProxy, and as the process's C++ service manager; calls from the peer (broker) arrive on
//       incomingThreads threads with Binder.getCallingUid() == peerUid
//   boolean serve(String socketPath, IBinder root, int maxThreads, int uid, int sandbox)
//       RpcServer::setupUnixDomainServer, root = Java Binder; listens when it returns. Every session of this socket gets the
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
// and android.os.ServiceManager.waitForServiceNative, which the host libandroid_runtime does not have
//   int innerPid(int pid)   the pid that process PID (as this process sees it) has in its own pid namespace, PID if unknown
//   String raise(int pid, int tid, int prio)   thread priority (ahl.Priority): jni/prio.c's ahl_raise, null without it
// and, once connected (an app process), the thread priority request to the broker for setpriority() of libahluid.so
// (jni/ahlprio.c): service "ahl.thread_priority" (ahl.Priority), transaction 1 (tid, niceness) -> 0 or an errno.
#include <android-base/logging.h>
#include <android_runtime/AndroidRuntime.h>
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
#include <map>
#include <mutex>
#include <string>
#include <thread>

namespace android {
// android_util_Binder.h (frameworks/base/core/jni); exported from the host libandroid_runtime by the patch series (aosp/patches)
extern jobject javaObjectForIBinder(JNIEnv* env, const sp<IBinder>& val);
extern sp<IBinder> ibinderForJavaObject(JNIEnv* env, jobject obj);
// libs/binder/IServiceManager.cpp: the C++ service manager API on an AIDL one
extern sp<IServiceManager> getServiceManagerShimFromAidlServiceManagerForTests(const sp<os::IServiceManager>& sm);
} // namespace android

using namespace android;

namespace {
jclass gAhl;

class AhlRuntime : public AndroidRuntime {
public:
    AhlRuntime() : AndroidRuntime(nullptr, 0) {}
    void onVmCreated(JNIEnv* env) override {
        AndroidRuntime::onVmCreated(env);
        android::base::InitLogging(nullptr, android::base::StderrLogger);
    }
    void onStarted() override {
        JNIEnv* env = AndroidRuntime::getJNIEnv();
        env->CallStaticVoidMethod(gAhl, env->GetStaticMethodID(gAhl, "setSystemProperties", "()V"));
        AndroidRuntime::onStarted();
    }
};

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

jobject rpcConnect(JNIEnv* env, jclass, jstring path, jint peerUid, jint incomingThreads) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    sp<RpcSession> session = RpcSession::make();
    session->setMaxIncomingThreads(incomingThreads);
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

jboolean rpcServe(JNIEnv* env, jclass, jstring path, jobject root, jint threads, jint uid, jint sandbox) {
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
    server->setMaxThreads(threads);
    server->setSupportedFileDescriptorTransportModes({RpcSession::FileDescriptorTransportMode::UNIX});
    server->setPerSessionRootObject([rootBinder, uid, sandbox](wp<RpcSession> weak, const void*, size_t) {
        sp<RpcSession> session = weak.promote();
        pid_t pid = 0;
        uid_t peerUid = 0;
        if (session == nullptr || !session->getCallerIdentity(&pid, &peerUid)) return sp<IBinder>(); // no peer: refuse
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

// The broker's own native code (android.os.ServiceManager.waitForService, libbinder_ndk) reaches its service manager
// (Broker.Sm, a Java Binder) as defaultServiceManager(), as native code on a device reaches servicemanager.
bool gServiceManagerInProcess = false;
void rpcSetServiceManager(JNIEnv* env, jclass, jobject sm) {
    gServiceManagerInProcess = true;
    setDefaultServiceManager(getServiceManagerShimFromAidlServiceManagerForTests(os::IServiceManager::asInterface(ibinderForJavaObject(env, sm))));
}

// android.os.ServiceManager.waitForServiceNative as frameworks/base/core/jni/android_os_ServiceManager.cpp has it (a
// source of the device's libandroid_runtime only): the wait on defaultServiceManager()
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
        {"connect", "(Ljava/lang/String;II)Landroid/os/IBinder;", (void*)rpcConnect},
        {"serve", "(Ljava/lang/String;Landroid/os/IBinder;III)Z", (void*)rpcServe},
        {"stop", "(Ljava/lang/String;)V", (void*)rpcStop},
        {"endSessions", "(Ljava/lang/String;I)V", (void*)rpcEndSessions},
        {"setServiceManager", "(Landroid/os/IBinder;)V", (void*)rpcSetServiceManager},
        {"innerPid", "(I)I", (void*)rpcInnerPid},
        {"raise", "(III)Ljava/lang/String;", (void*)rpcRaise},
};
const JNINativeMethod gServiceManager[] = {
        {"waitForServiceNative", "(Ljava/lang/String;)Landroid/os/IBinder;", (void*)serviceManagerWaitForService},
};
} // namespace

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
#ifndef AHL_DEVICE   // the device build's app_process has started AndroidRuntime already (libahl_d_rt_device)
    gAhl = static_cast<jclass>(env->NewGlobalRef(env->FindClass("ahl/D")));
    Vector<String8> args;
    AhlRuntime runtime;
    runtime.onVmCreated(env);
    runtime.start("AhlRuntime", args, false);
#endif
    if (env->RegisterNatives(env->FindClass("ahl/Rpc"), gRpc, sizeof gRpc / sizeof gRpc[0]) != 0) return JNI_ERR;
    if (env->RegisterNatives(env->FindClass("android/os/ServiceManager"), gServiceManager, 1) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
