// Stand-ins for the connectivity module JNI libraries: libframework-connectivity-tiramisu-jni (android.net.TrafficStats)
// Socket tagging is an Android eBPF accounting feature; on the desktop it is accepted without effect.
#include <jni.h>
JNIEXPORT jint JNICALL Java_android_net_TrafficStats_native_1tagSocketFd(JNIEnv* env, jclass c, jobject fd, jint tag, jint uid) { return 0; }
JNIEXPORT jint JNICALL Java_android_net_TrafficStats_native_1untagSocketFd(JNIEnv* env, jclass c, jobject fd) { return 0; }

// Stand-in for libframework-connectivity-jni (android.net.NetworkUtils). The broker's only network is the host's
// default network (ConnectivityService "connectivity"), so binding a socket or the process to it needs no socket mark:
// the host routes as for any desktop program. The bound handle is remembered as netd would.
#include <errno.h>
#include <sys/utsname.h>
#include <string.h>
static jlong bound;
JNIEXPORT jlong JNICALL Java_android_net_NetworkUtils_getBoundNetworkHandleForProcess(JNIEnv* env, jclass c) { return bound; }
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_bindProcessToNetworkHandle(JNIEnv* env, jclass c, jlong h) { bound = h; return JNI_TRUE; }
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_bindProcessToNetworkForHostResolution(JNIEnv* env, jclass c, jint netId) { return JNI_TRUE; }
JNIEXPORT jint JNICALL Java_android_net_NetworkUtils_bindSocketToNetworkHandle(JNIEnv* env, jclass c, jobject fd, jlong h) { return 0; }
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_isKernel64Bit(JNIEnv* env, jclass c) {
    struct utsname u; return uname(&u) == 0 && (strstr(u.machine, "64") != NULL);
}
JNIEXPORT jboolean JNICALL Java_android_net_NetworkUtils_isKernelX86(JNIEnv* env, jclass c) {
    struct utsname u; return uname(&u) == 0 && (strcmp(u.machine, "x86_64") == 0 || strncmp(u.machine, "i", 1) == 0);
}
