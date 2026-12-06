// JNI_OnLoad of libahl_d_rt: AndroidRuntime start like libahl_a3_rt's loader (callback ahl.D.setSystemProperties()),
// plus ahl.Rpc natives:
//   IBinder connect(String socketPath, int peerUid, int incomingThreads)
//       RpcSession::setupUnixDomainClient -> root object as BinderProxy, and as the process's C++ service manager; calls from the peer (broker) arrive on
//       incomingThreads threads with Binder.getCallingUid() == peerUid
//   boolean serve(String socketPath, IBinder root, int maxThreads, int uid)
//       RpcServer::setupUnixDomainServer, root = Java Binder; listens when it returns. Every session of this socket gets the
//       caller identity (SO_PEERCRED pid mapped to the app's own pid namespace, uid): the socket is bound into one app
//       sandbox only, whose user namespace uid the kernel reports as our own uid. Binders of one session handed to
//       another are forwarded (RpcSession::setForwardForeignBinders) with the original caller's identity. RPC threads are attached to the VM by libbinder (patch frameworks/native).
//   void stop(String socketPath)   ends serving: the socket is removed at once, its sessions and threads end
//   void setServiceManager(IBinder sm)   sm (the broker's) as the process's C++ service manager
// and android.os.ServiceManager.waitForServiceNative, which the host libandroid_runtime does not have
//   int outerPid(int uid, int pid)   the pid as this process (the broker) sees it of the caller with that uid and pid (0: none)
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
// apps run in their own pid namespace, and Binder.getCallingPid() must be the app's Process.myPid() (AttributionSource).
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
std::map<std::pair<uid_t, pid_t>, pid_t> gOuter;   // (uid, pid in its namespace) -> pid here, of the newest session (gServersMutex)

jint rpcOuterPid(JNIEnv*, jclass, jint uid, jint pid) {
    std::lock_guard<std::mutex> l(gServersMutex);
    auto it = gOuter.find({static_cast<uid_t>(uid), static_cast<pid_t>(pid)});
    return it == gOuter.end() ? 0 : it->second;
}

jstring rpcRaise(JNIEnv* env, jclass, jint pid, jint tid, jint prio) {
    static const auto raise = reinterpret_cast<int32_t (*)(pid_t, pid_t, int32_t, char*, size_t)>(dlsym(RTLD_DEFAULT, "ahl_raise"));
    if (raise == nullptr) return nullptr;   // not preloaded (jni/prio.c)
    char msg[400];
    int32_t r = raise(pid, tid, prio, msg, sizeof msg);
    return env->NewStringUTF(r == 0 ? msg : (std::string("error ") + msg).c_str());
}

jboolean rpcServe(JNIEnv* env, jclass, jstring path, jobject root, jint threads, jint uid) {
    RpcSession::setForwardForeignBinders(true);   // binders of one app handed to another go through us (broker)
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
    server->setPerSessionRootObject([rootBinder, uid](wp<RpcSession> weak, const void*, size_t) {
        sp<RpcSession> session = weak.promote();
        pid_t pid = 0;
        uid_t peerUid = 0;
        if (session == nullptr || !session->getCallerIdentity(&pid, &peerUid)) return sp<IBinder>(); // no peer: refuse
        pid_t inner = innermostPid(pid);
        {
            std::lock_guard<std::mutex> l(gServersMutex);
            gOuter[{static_cast<uid_t>(uid), inner}] = pid;
        }
        session->setCallerIdentity(inner, uid);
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

const JNINativeMethod gRpc[] = {
        {"connect", "(Ljava/lang/String;II)Landroid/os/IBinder;", (void*)rpcConnect},
        {"serve", "(Ljava/lang/String;Landroid/os/IBinder;II)Z", (void*)rpcServe},
        {"stop", "(Ljava/lang/String;)V", (void*)rpcStop},
        {"setServiceManager", "(Landroid/os/IBinder;)V", (void*)rpcSetServiceManager},
        {"outerPid", "(II)I", (void*)rpcOuterPid},
        {"raise", "(III)Ljava/lang/String;", (void*)rpcRaise},
};
const JNINativeMethod gServiceManager[] = {
        {"waitForServiceNative", "(Ljava/lang/String;)Landroid/os/IBinder;", (void*)serviceManagerWaitForService},
};
} // namespace

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    gAhl = static_cast<jclass>(env->NewGlobalRef(env->FindClass("ahl/D")));
    Vector<String8> args;
    AhlRuntime runtime;
    runtime.onVmCreated(env);
    runtime.start("AhlRuntime", args, false);
    if (env->RegisterNatives(env->FindClass("ahl/Rpc"), gRpc, sizeof gRpc / sizeof gRpc[0]) != 0) return JNI_ERR;
    if (env->RegisterNatives(env->FindClass("android/os/ServiceManager"), gServiceManager, 1) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
