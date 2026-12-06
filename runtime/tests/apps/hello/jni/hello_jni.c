/* Test JNI library of io.github.jimbambuli.ahl.hello, built for x86_64 and arm64-v8a against bionic (NDK-style stubs, hello_stubs.c):
 * JNI_OnLoad + RegisterNatives (Native.abi) and a by-name native (Java_..._add); snprintf comes from the app's libc. */
#include <jni.h>
#include <stdio.h>

static jstring abi(JNIEnv *env, jclass c)
{
	(void)c;
	char b[96];
#if defined(__aarch64__)
	snprintf(b, sizeof b, "%s via snprintf", "arm64");
#elif defined(__x86_64__)
	snprintf(b, sizeof b, "%s via snprintf", "x86_64");
#endif
	return (*env)->NewStringUTF(env, b);
}

JNIEXPORT jint JNICALL Java_io_github_jimbambuli_ahl_hello_Native_add(JNIEnv *env, jclass c, jint a, jint b) { (void)env; (void)c; return a + b; }

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r)
{
	(void)r;
	JNIEnv *env;
	if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
	jclass k = (*env)->FindClass(env, "io/github/jimbambuli/ahl/hello/Native");
	static const JNINativeMethod m[] = {{"abi", "()Ljava/lang/String;", (void *)abi}};
	if (!k || (*env)->RegisterNatives(env, k, m, 1)) return JNI_ERR;
	return JNI_VERSION_1_6;
}
