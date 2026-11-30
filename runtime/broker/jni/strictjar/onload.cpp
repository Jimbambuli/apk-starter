// libwegc_strictjar: android.util.jar.StrictJarFile natives (JAR signature verification of v1-signed APKs), AOSP's
// android_util_jar_StrictJarFile.cpp on libziparchive, registered when probe.D loads it. The host libandroid_runtime
// has them too but registers only the classes named in core_native_classes (box.sh).
#include <jni.h>
namespace android { int register_android_util_jar_StrictJarFile(JNIEnv* env); }
extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    return android::register_android_util_jar_StrictJarFile(env) < 0 ? JNI_ERR : JNI_VERSION_1_6;
}
