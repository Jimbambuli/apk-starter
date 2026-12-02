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

static JavaVM *vm;
static JNIEnv *env(void)
{
	JNIEnv *e = NULL;
	if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK)
		(*vm)->AttachCurrentThread(vm, (void **)&e, NULL);
	return e;
}

/* ---- ASensorManager (libandroid, android/sensor.h) ----
 * On the broker's SensorService through probe.SensorClient (broker/src/probe; frameworks/base/native/android/sensor.cpp and
 * libsensor on a device). Takes precedence over the stubs of the host libandroid_runtime (frameworks-base-0010): this library
 * is searched first. Events are ASensorEvents on a SOCK_SEQPACKET socket. Without SensorClient (no broker): no sensors. */
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <sys/socket.h>
typedef struct ALooper ALooper;
int ALooper_addFd(ALooper *looper, int fd, int ident, int events, int (*cb)(int, int, void *), void *data);
int ALooper_removeFd(ALooper *looper, int fd);
struct ASensor { int handle, type, min_delay, flags; float resolution; char *name, *vendor, *string_type; };
struct ASensorEventQueue { jlong id; int fd; ALooper *looper; };
typedef struct ASensor ASensor;
typedef struct ASensorEventQueue ASensorEventQueue;
static jclass c_sc;
static ASensor *sensors;
static ASensor const **sensor_list;
static int nsensors;
static pthread_once_t sensors_once = PTHREAD_ONCE_INIT;

static char *jdup(JNIEnv *e, jobjectArray a, int i)
{
	jstring s = (*e)->GetObjectArrayElement(e, a, i);
	const char *c = (*e)->GetStringUTFChars(e, s, NULL);
	char *r = strdup(c);
	(*e)->ReleaseStringUTFChars(e, s, c);
	(*e)->DeleteLocalRef(e, s);
	return r;
}
static void load_sensors(void)
{
	JNIEnv *e = env();
	if (c_sc) {
		jintArray ji = (*e)->CallStaticObjectMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "ndkInts", "()[I"));
		jobjectArray jn = (*e)->CallStaticObjectMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "ndkNames", "()[Ljava/lang/String;"));
		nsensors = (*e)->GetArrayLength(e, ji) / 5;
		sensors = calloc(nsensors + 1, sizeof *sensors);
		jint *v = (*e)->GetIntArrayElements(e, ji, NULL);
		for (int i = 0; i < nsensors; i++) {
			ASensor *s = &sensors[i];
			s->handle = v[5 * i]; s->type = v[5 * i + 1]; s->min_delay = v[5 * i + 2]; s->flags = v[5 * i + 3];
			memcpy(&s->resolution, &v[5 * i + 4], 4);
			s->name = jdup(e, jn, 3 * i); s->vendor = jdup(e, jn, 3 * i + 1); s->string_type = jdup(e, jn, 3 * i + 2);
		}
		(*e)->ReleaseIntArrayElements(e, ji, v, JNI_ABORT);
		(*e)->DeleteLocalRef(e, ji); (*e)->DeleteLocalRef(e, jn);
	}
	sensor_list = calloc(nsensors + 1, sizeof *sensor_list);
	for (int i = 0; i < nsensors; i++)
		sensor_list[i] = &sensors[i];
}
static int sensor_call(const char *m, const char *sig, jlong a, jint b, jint c)
{
	JNIEnv *e = env();
	return (*e)->CallStaticIntMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, m, sig), a, b, c);
}
void *ASensorManager_getInstanceForPackage(const char *pkg) { static int instance; return &instance; }
void *ASensorManager_getInstance(void) { return ASensorManager_getInstanceForPackage(NULL); }
int ASensorManager_getSensorList(void *m, ASensor const *const **list)
{
	if (!m)
		return -EINVAL;
	pthread_once(&sensors_once, load_sensors);
	if (list)
		*list = sensor_list;
	return nsensors;
}
ssize_t ASensorManager_getDynamicSensorList(void *m, ASensor const *const **list)
{
	static ASensor const *none[1];
	if (!m)
		return -EINVAL;
	if (list)
		*list = none;
	return 0;
}
ASensor const *ASensorManager_getDefaultSensorEx(void *m, int type, _Bool wakeup)
{
	pthread_once(&sensors_once, load_sensors);
	for (int i = 0; m && i < nsensors; i++)
		if (sensors[i].type == type && (sensors[i].flags & 1) == wakeup)
			return &sensors[i];
	return NULL;
}
/* SensorManager::getDefaultSensor: the wake-up one for proximity (and the types there are none of), else the other */
ASensor const *ASensorManager_getDefaultSensor(void *m, int type) { return ASensorManager_getDefaultSensorEx(m, type, type == 8); }
ASensorEventQueue *ASensorManager_createEventQueue(void *m, ALooper *looper, int ident, int (*cb)(int, int, void *), void *data)
{
	JNIEnv *e = env();
	if (!m || !looper || !c_sc)
		return NULL;
	jstring pkg = (*e)->NewStringUTF(e, "");
	jlong id = (*e)->CallStaticLongMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "open", "(Ljava/lang/String;)J"), pkg);
	(*e)->DeleteLocalRef(e, pkg);
	if (!id)
		return NULL;
	ASensorEventQueue *q = calloc(1, sizeof *q);
	q->id = id; q->looper = looper;
	q->fd = sensor_call("ndkFd", "(J)I", id, 0, 0);
	ALooper_addFd(looper, q->fd, ident, 1 /* ALOOPER_EVENT_INPUT */, cb, data);
	return q;
}
int ASensorManager_destroyEventQueue(void *m, ASensorEventQueue *q)
{
	if (!m || !q)
		return -EINVAL;
	JNIEnv *e = env();
	ALooper_removeFd(q->looper, q->fd);
	(*e)->CallStaticVoidMethod(e, c_sc, (*e)->GetStaticMethodID(e, c_sc, "close", "(J)V"), q->id);
	free(q);
	return 0;
}
int ASensorEventQueue_registerSensor(ASensorEventQueue *q, ASensor const *s, int32_t us, int64_t latency)
{
	if (!q || !s || us < 0 || latency < 0)
		return -EINVAL;
	return sensor_call("enable", "(JII)I", q->id, s->handle, us);
}
int ASensorEventQueue_enableSensor(ASensorEventQueue *q, ASensor const *s)
{
	return ASensorEventQueue_registerSensor(q, s, 200000 /* SENSOR_DELAY_NORMAL, as SensorEventQueue::enableSensor */, 0);
}
int ASensorEventQueue_setEventRate(ASensorEventQueue *q, ASensor const *s, int32_t us) { return ASensorEventQueue_registerSensor(q, s, us, 0); }
int ASensorEventQueue_disableSensor(ASensorEventQueue *q, ASensor const *s)
{
	return !q || !s ? -EINVAL : sensor_call("disable", "(JI)I", q->id, s->handle, 0);
}
int ASensorEventQueue_hasEvents(ASensorEventQueue *q)
{
	if (!q)
		return -EINVAL;
	struct pollfd p = {q->fd, POLLIN, 0};
	int n = poll(&p, 1, 0);
	return n < 0 ? -errno : n && !(p.revents & POLLIN) ? -1 : n;
}
ssize_t ASensorEventQueue_getEvents(ASensorEventQueue *q, void *events, size_t count)
{
	size_t n = 0;
	if (!q || !events)
		return -EINVAL;
	while (n < count && recv(q->fd, (char *)events + n * 104, 104 /* sizeof(ASensorEvent) */, MSG_DONTWAIT) == 104)
		n++;
	return n ? (ssize_t)n : -EAGAIN;
}
int ASensorEventQueue_requestAdditionalInfoEvents(ASensorEventQueue *q, _Bool enable) { return q ? 0 : -EINVAL; }
const char *ASensor_getName(ASensor const *s) { return s ? s->name : NULL; }
const char *ASensor_getVendor(ASensor const *s) { return s ? s->vendor : NULL; }
int ASensor_getType(ASensor const *s) { return s ? s->type : -1 /* ASENSOR_TYPE_INVALID */; }
float ASensor_getResolution(ASensor const *s) { return s ? s->resolution : __builtin_nanf(""); }
int ASensor_getMinDelay(ASensor const *s) { return s ? s->min_delay : (int)0x80000000 /* ASENSOR_DELAY_INVALID */; }
int ASensor_getFifoMaxEventCount(ASensor const *s) { return s ? 0 : -1; }
int ASensor_getFifoReservedEventCount(ASensor const *s) { return s ? 0 : -1; }
const char *ASensor_getStringType(ASensor const *s) { return s ? s->string_type : NULL; }
int ASensor_getReportingMode(ASensor const *s) { return s ? s->flags >> 1 & 7 : -1; }
_Bool ASensor_isWakeUpSensor(ASensor const *s) { return s && (s->flags & 1); }
int ASensor_getHandle(ASensor const *s) { return s ? s->handle : -1; }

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
	(void)r;
	vm = v;
	publish_properties();
	JNIEnv *e = env();
	jclass sc = (*e)->FindClass(e, "probe/SensorClient");
	if (sc)
		c_sc = (*e)->NewGlobalRef(e, sc);
	else
		(*e)->ExceptionClear(e);
	fprintf(stderr, "wvndk: loaded\n");
	return JNI_VERSION_1_6;
}
