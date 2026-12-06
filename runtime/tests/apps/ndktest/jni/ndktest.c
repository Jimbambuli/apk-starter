/* Native side of io.github.jimbambuli.ahl.ndktest (bionic x86_64 and arm64). */
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>

/* Table libraries (tools/ndk-symbols.py): NEEDED is the NDK library, every public name of it a weak reference */
JNIEXPORT jobjectArray JNICALL Java_io_github_jimbambuli_ahl_ndktest_Main_missing(JNIEnv *e, jclass c, jstring lib)
{
	const char *path = (*e)->GetStringUTFChars(e, lib, NULL);
	void *h = dlopen(path, RTLD_NOW);
	const char *const *names = h ? dlsym(h, "t_names") : NULL;
	void *const *addrs = h ? dlsym(h, "t_addrs") : NULL;
	char first[400];
	uint32_t n = 0, miss = 0;
	if (names && addrs)
		for (; names[n]; n++)
			miss += !addrs[n];
	if (names && addrs)
		snprintf(first, sizeof first, "%u names", n);
	else
		snprintf(first, sizeof first, "NOT LOADED %s", dlerror());
	jobjectArray r = (*e)->NewObjectArray(e, (jsize)(miss + 1), (*e)->FindClass(e, "java/lang/String"), NULL);
	(*e)->SetObjectArrayElement(e, r, 0, (*e)->NewStringUTF(e, first));
	for (uint32_t i = 0, k = 1; i < n; i++)
		if (!addrs[i]) {
			jstring s = (*e)->NewStringUTF(e, names[i]);
			(*e)->SetObjectArrayElement(e, r, (jsize)k++, s);
			(*e)->DeleteLocalRef(e, s);
		}
	(*e)->ReleaseStringUTFChars(e, lib, path);
	return r;
}

/* ArtMethod (art_method.h, 64-bit): declaring class, access flags, dex method index, method index, hotness: 16 bytes, then data_ */
JNIEXPORT jlong JNICALL Java_io_github_jimbambuli_ahl_ndktest_Main_entry(JNIEnv *e, jclass c, jobject m)
{
	return *(jlong *)((char *)(*e)->FromReflectedMethod(e, m) + 16);
}
