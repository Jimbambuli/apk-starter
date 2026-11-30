// Stand-in for frameworks/base/core/jni/core_jni_helpers.h with only what android_util_jar_StrictJarFile.cpp (compiled
// unchanged from the AOSP tree, copied next to this file) uses; the real header pulls in AndroidRuntime.
#pragma once
#include <nativehelper/JNIHelp.h>
#include <stdio.h>
#include <stdlib.h>
#ifndef NELEM
#define NELEM(x) ((int)(sizeof(x) / sizeof((x)[0])))
#endif
namespace android {
static inline void die(const char* what) { fprintf(stderr, "wegc_strictjar: %s\n", what); abort(); }
static inline jclass FindClassOrDie(JNIEnv* env, const char* n) { jclass c = env->FindClass(n); if (!c) die(n); return c; }
template <typename T> static inline T MakeGlobalRefOrDie(JNIEnv* env, T in) { jobject r = env->NewGlobalRef(in); if (!r) die("global ref"); return static_cast<T>(r); }
static inline jmethodID GetMethodIDOrDie(JNIEnv* env, jclass c, const char* n, const char* s) { jmethodID m = env->GetMethodID(c, n, s); if (!m) die(n); return m; }
}
using android::FindClassOrDie; using android::MakeGlobalRefOrDie; using android::GetMethodIDOrDie;
