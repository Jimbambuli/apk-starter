/* NDK part of io.github.jimbambuli.ahl.hwtest: ASensorManager (list, default sensor, event queue with a callback on the main looper). */
#include <android/looper.h>
#include <android/sensor.h>
#include <jni.h>
#include <stdio.h>

static char line[512];
static int events;
static ASensorEventQueue *queue;
static const ASensor *light;

static int on_events(int fd, int ev, void *data)
{
	(void)fd; (void)ev; (void)data;
	ASensorEvent e;
	while (ASensorEventQueue_getEvents(queue, &e, 1) > 0)
		if (!events++)
			snprintf(line, sizeof line, "event sensor type %d value %d.%03d", e.type, (int)e.data[0], (int)(e.data[0] * 1000) % 1000);
	ASensorEventQueue_disableSensor(queue, light);
	return 1;
}
JNIEXPORT jstring JNICALL Java_io_github_jimbambuli_ahl_hwtest_Main_ndkStart(JNIEnv *env, jclass c)
{
	(void)c;
	char b[512];
	ASensorList list;
	ASensorManager *m = ASensorManager_getInstanceForPackage("io.github.jimbambuli.ahl.hwtest");
	int n = ASensorManager_getSensorList(m, &list), k = snprintf(b, sizeof b, "%d sensors:", n);
	for (int i = 0; i < n; i++)
		k += snprintf(b + k, sizeof b - k, " [%s type %d %s]", ASensor_getName(list[i]), ASensor_getType(list[i]), ASensor_getStringType(list[i]));
	light = ASensorManager_getDefaultSensor(m, ASENSOR_TYPE_LIGHT);
	if (light) {
		queue = ASensorManager_createEventQueue(m, ALooper_forThread(), ALOOPER_POLL_CALLBACK, on_events, NULL);
		k += snprintf(b + k, sizeof b - k, " enable %d", ASensorEventQueue_enableSensor(queue, light));
	}
	return (*env)->NewStringUTF(env, b);
}
JNIEXPORT jstring JNICALL Java_io_github_jimbambuli_ahl_hwtest_Main_ndkEvents(JNIEnv *env, jclass c) { (void)c; return (*env)->NewStringUTF(env, line); }
