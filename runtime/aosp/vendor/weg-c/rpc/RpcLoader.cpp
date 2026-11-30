// JNI_OnLoad of libprobe_d_rt: AndroidRuntime start like probe a2's loader (callback probe.D.setSystemProperties()),
// android.os.Trace / DisplayEventReceiver stand-ins as in a2, plus probe.Rpc natives:
//   IBinder connect(String socketPath, int peerUid, int incomingThreads)
//       RpcSession::setupUnixDomainClient -> root object as BinderProxy; calls from the peer (broker) arrive on
//       incomingThreads threads with Binder.getCallingUid() == peerUid
//   boolean serve(String socketPath, IBinder root, int maxThreads, int uid)
//       RpcServer::setupUnixDomainServer, root = Java Binder; listens when it returns. Every session of this socket gets the
//       caller identity (SO_PEERCRED pid mapped to the app's own pid namespace, uid): the socket is bound into one app
//       sandbox only, whose user namespace uid the kernel reports as our own uid. Binders of one session handed to
//       another are forwarded (RpcSession::setForwardForeignBinders) with the original caller's identity. RPC threads are attached to the VM by libbinder (patch frameworks/native).
//   void stop(String socketPath)   ends serving: the socket is removed at once, its sessions and threads end
#include <android-base/logging.h>
#include <android_runtime/AndroidRuntime.h>
#include <binder/Parcel.h>
#include <binder/RpcServer.h>
#include <binder/RpcSession.h>
#include <jni.h>
#include <log/log.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <map>
#include <mutex>
#include <string>
#include <thread>

namespace android {
// android_util_Binder.h (frameworks/base/core/jni); exported from the host libandroid_runtime by the probe patch
extern jobject javaObjectForIBinder(JNIEnv* env, const sp<IBinder>& val);
extern sp<IBinder> ibinderForJavaObject(JNIEnv* env, jobject obj);
} // namespace android

using namespace android;

namespace {
jclass gProbe;

void tBool(JNIEnv*, jclass, jboolean) {}
void tCounter(JNIEnv*, jclass, jlong, jstring, jlong) {}
void tName(JNIEnv*, jclass, jlong, jstring) {}
void tNameInt(JNIEnv*, jclass, jlong, jstring, jint) {}
void tNameNameInt(JNIEnv*, jclass, jlong, jstring, jstring, jint) {}
void tNameName(JNIEnv*, jclass, jlong, jstring, jstring) {}
jboolean tIsTagEnabled(jlong) { return JNI_FALSE; }
void tEnd(jlong) {}
const JNINativeMethod gTrace[] = {
        {"nativeSetAppTracingAllowed", "(Z)V", (void*)tBool},
        {"nativeSetTracingEnabled", "(Z)V", (void*)tBool},
        {"nativeTraceCounter", "(JLjava/lang/String;J)V", (void*)tCounter},
        {"nativeTraceBegin", "(JLjava/lang/String;)V", (void*)tName},
        {"nativeAsyncTraceBegin", "(JLjava/lang/String;I)V", (void*)tNameInt},
        {"nativeAsyncTraceEnd", "(JLjava/lang/String;I)V", (void*)tNameInt},
        {"nativeAsyncTraceForTrackBegin", "(JLjava/lang/String;Ljava/lang/String;I)V", (void*)tNameNameInt},
        {"nativeAsyncTraceForTrackEnd", "(JLjava/lang/String;I)V", (void*)tNameInt},
        {"nativeInstant", "(JLjava/lang/String;)V", (void*)tName},
        {"nativeInstantForTrack", "(JLjava/lang/String;Ljava/lang/String;)V", (void*)tNameName},
        {"nativeIsTagEnabled", "(J)Z", (void*)tIsTagEnabled},
        {"nativeTraceEnd", "(J)V", (void*)tEnd},
};

class ProbeRuntime : public AndroidRuntime {
public:
    ProbeRuntime() : AndroidRuntime(nullptr, 0) {}
    void onVmCreated(JNIEnv* env) override {
        AndroidRuntime::onVmCreated(env);
        android::base::InitLogging(nullptr, android::base::StderrLogger);
    }
    void onStarted() override {
        JNIEnv* env = AndroidRuntime::getJNIEnv();
        env->CallStaticVoidMethod(gProbe, env->GetStaticMethodID(gProbe, "setSystemProperties", "()V"));
        AndroidRuntime::onStarted();
    }
};

void noFree(void*) {}
jlong dInit(JNIEnv*, jclass, jobject, jobject, jobject, jint, jint, jlong) { return 1; }
jlong dFinalizer(JNIEnv*, jclass) { return reinterpret_cast<jlong>(&noFree); }
void dSchedule(JNIEnv*, jclass, jlong) {}
jobject dLatest(JNIEnv*, jclass, jlong) { return nullptr; }
const JNINativeMethod gDisplayEventReceiver[] = {
        {"nativeInit", "(Ljava/lang/ref/WeakReference;Ljava/lang/ref/WeakReference;Landroid/os/MessageQueue;IIJ)J", (void*)dInit},
        {"nativeGetDisplayEventReceiverFinalizer", "()J", (void*)dFinalizer},
        {"nativeScheduleVsync", "(J)V", (void*)dSchedule},
        {"nativeGetLatestVsyncEventData", "(J)Landroid/view/DisplayEventReceiver$VsyncEventData;", (void*)dLatest},
};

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
    return javaObjectForIBinder(env, session->getRootObject());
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
        session->setCallerIdentity(innermostPid(pid), uid);
        return rootBinder;
    });
    std::lock_guard<std::mutex> l(gServersMutex);
    gServers[p] = server;
    server->start();
    return JNI_TRUE;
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
};
} // namespace

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    gProbe = static_cast<jclass>(env->NewGlobalRef(env->FindClass("probe/D")));
    Vector<String8> args;
    ProbeRuntime runtime;
    runtime.onVmCreated(env);
    runtime.start("ProbeRuntime", args, false);
    if (env->RegisterNatives(env->FindClass("android/os/Trace"), gTrace, 12) != 0) return JNI_ERR;
    if (env->RegisterNatives(env->FindClass("android/view/DisplayEventReceiver"), gDisplayEventReceiver, 4) != 0) return JNI_ERR;
    if (env->RegisterNatives(env->FindClass("probe/Rpc"), gRpc, 3) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
