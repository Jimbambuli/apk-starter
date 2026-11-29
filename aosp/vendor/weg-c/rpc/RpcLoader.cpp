// JNI_OnLoad of libprobe_d_rt: AndroidRuntime start like probe a2's loader (callback probe.D.setSystemProperties()),
// android.os.Trace / DisplayEventReceiver stand-ins as in a2, plus probe.Rpc natives:
//   IBinder connect(String socketPath, int peerUid, int incomingThreads)
//       RpcSession::setupUnixDomainClient -> root object as BinderProxy; calls from the peer (broker) arrive on
//       incomingThreads threads with Binder.getCallingUid() == peerUid
//   void serve(String socketPath, IBinder root, int maxThreads, int uid)
//       RpcServer::setupUnixDomainServer, root = Java Binder; blocks (join). Every session of this socket gets the
//       caller identity (SO_PEERCRED pid, uid): the socket is bound into one app sandbox only, whose user namespace
//       uid the kernel reports as our own uid. RPC threads are attached to the VM by libbinder (patch frameworks/native).
#include <android-base/logging.h>
#include <android_runtime/AndroidRuntime.h>
#include <binder/RpcServer.h>
#include <binder/RpcSession.h>
#include <jni.h>
#include <log/log.h>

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
    return javaObjectForIBinder(env, session->getRootObject());
}

void rpcServe(JNIEnv* env, jclass, jstring path, jobject root, jint threads, jint uid) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    sp<RpcServer> server = RpcServer::make();
    status_t st = server->setupUnixDomainServer(p);
    env->ReleaseStringUTFChars(path, p);
    if (st != OK) { LOG(FATAL) << "setupUnixDomainServer: " << statusToString(st); }
    sp<IBinder> rootBinder = ibinderForJavaObject(env, root);
    server->setMaxThreads(threads);
    server->setSupportedFileDescriptorTransportModes({RpcSession::FileDescriptorTransportMode::UNIX});
    server->setPerSessionRootObject([rootBinder, uid](wp<RpcSession> weak, const void*, size_t) {
        sp<RpcSession> session = weak.promote();
        pid_t pid = 0;
        uid_t peerUid = 0;
        if (session == nullptr || !session->getCallerIdentity(&pid, &peerUid)) return sp<IBinder>(); // no peer: refuse
        session->setCallerIdentity(pid, uid);
        return rootBinder;
    });
    server->join();
}

const JNINativeMethod gRpc[] = {
        {"connect", "(Ljava/lang/String;II)Landroid/os/IBinder;", (void*)rpcConnect},
        {"serve", "(Ljava/lang/String;Landroid/os/IBinder;II)V", (void*)rpcServe},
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
    if (env->RegisterNatives(env->FindClass("probe/Rpc"), gRpc, 2) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
