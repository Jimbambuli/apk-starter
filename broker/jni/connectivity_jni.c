// Stand-in for the connectivity module's libframework-connectivity-tiramisu-jni (loaded by android.net.TrafficStats).
// Socket tagging is an Android eBPF accounting feature; on the desktop it is accepted without effect.
#include <jni.h>
JNIEXPORT jint JNICALL Java_android_net_TrafficStats_native_1tagSocketFd(JNIEnv* env, jclass c, jobject fd, jint tag, jint uid) { return 0; }
JNIEXPORT jint JNICALL Java_android_net_TrafficStats_native_1untagSocketFd(JNIEnv* env, jclass c, jobject fd) { return 0; }
