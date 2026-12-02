/* wvndk: the NDK pieces libwebviewchromium.so links against (libandroid, libmediandk, libaaudio),
 * as one glibc library that bionic_translation maps those names to. Only what the WebView start actually reaches is real:
 *  - ALooper_* and most of libandroid come from AOSP's own sources in the host libandroid_runtime (DT_NEEDED,
 *    frameworks-base-0010, -0015): ALooper is the android::Looper the Java MessageQueue polls, as on Android.
 * Every other NDK function is left unresolved and bound by bionic_translation's LINKER_DIE_AT_RUNTIME stub, which
 * aborts with the name if it is ever called. */
#define _GNU_SOURCE
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ---- android/multinetwork.h (libandroid): AOSP's net.c on netd_shim.c (aosp/vendor/weg-c/net) ----
 * bionic's resolver of libc_bio for android_getaddrinfofornetwork (bionic's struct addrinfo, which the caller frees with
 * bionic's freeaddrinfo) */
#include <netdb.h>
int bionic_getaddrinfo(const char *node, const char *service, const struct addrinfo *hints, struct addrinfo **res);
int android_getaddrinfofornet(const char *node, const char *service, const struct addrinfo *hints, unsigned netid, unsigned mark, struct addrinfo **res)
{
	(void)netid; (void)mark;
	return bionic_getaddrinfo(node, service, hints, res);
}

/* ---- android/storage_manager.h (libandroid) ----
 * OBB files are mounted by vold through StorageManagerService, which is not here: as a device on which the mount fails, each
 * request is answered on another thread (StorageManager's listener) with AOBB_STATE_ERROR_COULD_NOT_MOUNT, an unmount with
 * AOBB_STATE_ERROR_NOT_MOUNTED. OBB files are still readable as files (and with AObbScanner). */
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
typedef void (*obb_cb)(const char *filename, const int32_t state, void *data);
struct AStorageManager { int unused; };
struct obb_answer { obb_cb cb; void *data; int32_t state; char *file; };
static void *obb_tell(void *a)
{
	struct obb_answer *o = a;
	o->cb(o->file, o->state, o->data);
	free(o->file);
	free(o);
	return NULL;
}
static void obb_answer(const char *file, obb_cb cb, void *data, int32_t state)
{
	pthread_t t;
	struct obb_answer *o = calloc(1, sizeof *o);
	if (!cb || !o || !(o->file = strdup(file ? file : ""))) { free(o); return; }
	o->cb = cb; o->data = data; o->state = state;
	if (pthread_create(&t, NULL, obb_tell, o) == 0) pthread_detach(t);
	else { free(o->file); free(o); }
}
struct AStorageManager *AStorageManager_new(void) { return calloc(1, sizeof(struct AStorageManager)); }
void AStorageManager_delete(struct AStorageManager *m) { free(m); }
void AStorageManager_mountObb(struct AStorageManager *m, const char *file, const char *key, obb_cb cb, void *data)
{
	(void)m; (void)key;
	obb_answer(file, cb, data, 21 /* AOBB_STATE_ERROR_COULD_NOT_MOUNT */);
}
void AStorageManager_unmountObb(struct AStorageManager *m, const char *file, const int force, obb_cb cb, void *data)
{
	(void)m; (void)force;
	obb_answer(file, cb, data, 23 /* AOBB_STATE_ERROR_NOT_MOUNTED */);
}
int AStorageManager_isObbMounted(struct AStorageManager *m, const char *file) { (void)m; (void)file; return 0; }
const char *AStorageManager_getMountedObbPath(struct AStorageManager *m, const char *file) { (void)m; (void)file; return NULL; }

/* System properties for bionic code: libc_bio keeps them in-process and only knows what the host side publishes
 * (btl_system_property_set, as ATL's SystemProperties does). On a device init loads build.prop for every process;
 * here the same file (/system/build.prop of our sysroot), limited to what native code asks for (libc_bio holds 64):
 * ro.build.version.* (android_get_device_api_level), build type, product/ABI. */
#include <string.h>
bool btl_system_property_set(const char *name, const char *value);
static void publish_properties(void)
{
	FILE *f = fopen("/system/build.prop", "r");
	char l[512];
	int n = 0;
	if (!f)
		return;
	while (fgets(l, sizeof l, f)) {
		char *e = strchr(l, '='), *nl = strchr(l, '\n');
		if (l[0] == '#' || !e)
			continue;
		if (nl)
			*nl = 0;
		*e = 0;
		if (strncmp(l, "ro.build.version.", 17) && strcmp(l, "ro.build.type") && strcmp(l, "ro.debuggable") &&
		    strncmp(l, "ro.product.cpu.", 15) && strcmp(l, "ro.product.model") && strcmp(l, "ro.product.manufacturer") &&
		    strcmp(l, "ro.product.brand") && strcmp(l, "ro.product.device") && strcmp(l, "ro.product.name"))
			continue;
		if (btl_system_property_set(l, e + 1))
			n++;
	}
	fclose(f);
	fprintf(stderr, "wvndk: %d system properties published for bionic code\n", n);
}
/* loaded by probe.D (System.loadLibrary) before the app starts */
JNIEXPORT jint JNI_OnLoad(JavaVM *v, void *r)
{
	(void)v; (void)r;
	publish_properties();
	fprintf(stderr, "wvndk: loaded\n");
	return JNI_VERSION_1_6;
}
