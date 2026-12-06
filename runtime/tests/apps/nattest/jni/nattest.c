/* io.github.jimbambuli.ahl.nattest: NativeActivity with the NDK's android_native_app_glue: life cycle, window (EGL), input queue, choreographer,
 * configuration and assets of a native app, x86_64 and arm64 (tests/smoke/native.sh). Output on stderr, "NAT ...". */
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <android/choreographer.h>
#include <android/keycodes.h>
#include <android/window.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include "android_native_app_glue.h"

static void say(const char *fmt, ...)
{
	char b[400] = "NAT ";
	va_list a;
	va_start(a, fmt);
	int n = vsnprintf(b + 4, sizeof b - 5, fmt, a) + 4;
	va_end(a);
	if (n > (int)sizeof b - 2)
		n = sizeof b - 2;
	b[n++] = '\n';
	if (write(2, b, n) < 0)
		return;
}

static struct android_app *app;
static EGLDisplay dpy;
static EGLSurface surface = EGL_NO_SURFACE;
static EGLContext ctx;
static AChoreographer *chor;
static int64_t last, first, frames, skipped, wakeMax, period, vsyncs64;
static int32_t w, h, tid;
static float red;
static bool posted, stopped;

static int64_t now(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void draw(void)
{
	if (surface == EGL_NO_SURFACE)
		return;
	EGLint sw = 0, sh = 0;
	eglQuerySurface(dpy, surface, EGL_WIDTH, &sw);
	eglQuerySurface(dpy, surface, EGL_HEIGHT, &sh);
	if (sw != w || sh != h) {
		w = sw;
		h = sh;
		say("surface %dx%d window %dx%d", w, h, ANativeWindow_getWidth(app->window), ANativeWindow_getHeight(app->window));
	}
	glViewport(0, 0, w, h);
	glClearColor(red, 0.5f, 0.25f, 1);
	glClear(GL_COLOR_BUFFER_BIT);
	if (!eglSwapBuffers(dpy, surface))
		say("swap failed %x", eglGetError());
}

static void frame64(int64_t t, void *data)
{
	vsyncs64 += t == *(int64_t *)data || t > 0;
}

/* one frame of the display: its time, its timelines, how late the thread woke, whether frames were left out */
static void vsync(const AChoreographerFrameCallbackData *d, void *data)
{
	static int64_t t;
	int64_t n = now();
	t = AChoreographerFrameCallbackData_getFrameTimeNanos(d);
	size_t len = AChoreographerFrameCallbackData_getFrameTimelinesLength(d), p = AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex(d);
	int64_t shown = AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(d, p);
	int64_t deadline = AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(d, p);
	posted = false;
	if (stopped)
		return;
	if (frames == 0) {
		first = t;
		say("vsync thread %s timelines %s id %s deadline %s shown %s", gettid() == tid ? "own" : "other", len > 1 && len <= 7 ? "ok" : "?",
		    AChoreographerFrameCallbackData_getFrameTimelineVsyncId(d, p) > 0 ? "ok" : "?", deadline > t ? "ok" : "?", shown >= deadline ? "ok" : "?");
	} else {
		int64_t k = period ? (t - last + period / 2) / period : 1;
		if (k > 1)
			skipped += k - 1;
		if (n - t > wakeMax)
			wakeMax = n - t;
	}
	last = t;
	if (++frames % 120 == 0)
		say("frames %lld in %.1f periods, left out %lld, period %lld, latest wake %.2f ms, frame64 %lld", (long long)frames,
		    period ? (double)(t - first) / period : 0, (long long)skipped, (long long)period, wakeMax / 1e6, (long long)vsyncs64);
	draw();
	AChoreographer_postFrameCallback64(chor, frame64, &t);
	AChoreographer_postVsyncCallback(chor, vsync, NULL);
	posted = true;
}

static void rate(int64_t p, void *data)
{
	say("refresh period %lld", (long long)p);
	period = p;
}

static void open_window(void)
{
	const EGLint attribs[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
	const EGLint ca[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
	EGLConfig config;
	EGLint n = 0, format = 0;
	if (!ctx) {
		dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
		eglInitialize(dpy, NULL, NULL);
		eglChooseConfig(dpy, attribs, &config, 1, &n);
		ctx = eglCreateContext(dpy, config, EGL_NO_CONTEXT, ca);
	} else
		eglChooseConfig(dpy, attribs, &config, 1, &n);
	eglGetConfigAttrib(dpy, config, EGL_NATIVE_VISUAL_ID, &format);
	ANativeWindow_setBuffersGeometry(app->window, 0, 0, format);
	surface = eglCreateWindowSurface(dpy, config, app->window, NULL);
	eglMakeCurrent(dpy, surface, surface, ctx);
	say("window %dx%d egl %s", ANativeWindow_getWidth(app->window), ANativeWindow_getHeight(app->window), surface != EGL_NO_SURFACE ? "ok" : "failed");
	stopped = false;
	draw();
	if (!posted) {
		AChoreographer_postVsyncCallback(chor, vsync, NULL);
		posted = true;
	}
}

static void on_cmd(struct android_app *a, int32_t cmd)
{
	static const char *const names[] = {"INPUT_CHANGED", "INIT_WINDOW", "TERM_WINDOW", "WINDOW_RESIZED", "WINDOW_REDRAW_NEEDED", "CONTENT_RECT_CHANGED",
		"GAINED_FOCUS", "LOST_FOCUS", "CONFIG_CHANGED", "LOW_MEMORY", "START", "RESUME", "SAVE_STATE", "PAUSE", "STOP", "DESTROY"};
	say("cmd %s%s", cmd >= 0 && cmd < 16 ? names[cmd] : "?", cmd == APP_CMD_INPUT_CHANGED ? (a->inputQueue ? " queue" : " none") : "");
	switch (cmd) {
	case APP_CMD_INIT_WINDOW:
		if (a->window)
			open_window();
		break;
	case APP_CMD_TERM_WINDOW:
		stopped = true;
		eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
		if (surface != EGL_NO_SURFACE)
			eglDestroySurface(dpy, surface);
		surface = EGL_NO_SURFACE;
		break;
	case APP_CMD_CONFIG_CHANGED:
		say("config %dx%d dp density %d", AConfiguration_getScreenWidthDp(a->config), AConfiguration_getScreenHeightDp(a->config), AConfiguration_getDensity(a->config));
		break;
	case APP_CMD_SAVE_STATE:
		a->savedState = strdup("state");
		a->savedStateSize = 6;
		break;
	}
}

static int32_t on_input(struct android_app *a, AInputEvent *e)
{
	if (AInputEvent_getType(e) == AINPUT_EVENT_TYPE_KEY) {
		int32_t code = AKeyEvent_getKeyCode(e), action = AKeyEvent_getAction(e);
		say("key %s code %d scan %d meta %x repeat %d dev %d source %x flags %x", action == AKEY_EVENT_ACTION_DOWN ? "down" : "up", code, AKeyEvent_getScanCode(e),
		    AKeyEvent_getMetaState(e), AKeyEvent_getRepeatCount(e), AInputEvent_getDeviceId(e), AInputEvent_getSource(e), AKeyEvent_getFlags(e));
		if (action == AKEY_EVENT_ACTION_UP)
			switch (code) {
			case AKEYCODE_Q: ANativeActivity_finish(a->activity); break;
			case AKEYCODE_I: ANativeActivity_showSoftInput(a->activity, ANATIVEACTIVITY_SHOW_SOFT_INPUT_FORCED); break;
			case AKEYCODE_O: ANativeActivity_hideSoftInput(a->activity, 0); break;
			case AKEYCODE_F: ANativeActivity_setWindowFlags(a->activity, AWINDOW_FLAG_KEEP_SCREEN_ON, 0); ANativeActivity_setWindowFormat(a->activity, WINDOW_FORMAT_RGBA_8888); say("flags set"); break;
			case AKEYCODE_P: stopped = true; say("still"); break;        /* no frame, no vsync from here on */
			case AKEYCODE_R: stopped = false; frames = skipped = wakeMax = 0;
				if (!posted) { AChoreographer_postVsyncCallback(chor, vsync, NULL); posted = true; } break;
			}
		return code == AKEYCODE_BACK ? 0 : 1;
	}
	int32_t action = AMotionEvent_getAction(e), src = AInputEvent_getSource(e);
	if (action == AMOTION_EVENT_ACTION_HOVER_MOVE)
		return 1;
	say("motion action %d source %x pointers %d x %.0f y %.0f raw %.0f,%.0f buttons %x scroll %.0f axes %.2f,%.2f,%.2f,%.2f tool %d age %s", action, src,
	    (int)AMotionEvent_getPointerCount(e), AMotionEvent_getX(e, 0), AMotionEvent_getY(e, 0), AMotionEvent_getRawX(e, 0), AMotionEvent_getRawY(e, 0),
	    AMotionEvent_getButtonState(e), AMotionEvent_getAxisValue(e, AMOTION_EVENT_AXIS_VSCROLL, 0), AMotionEvent_getAxisValue(e, AMOTION_EVENT_AXIS_X, 0),
	    AMotionEvent_getAxisValue(e, AMOTION_EVENT_AXIS_Z, 0), AMotionEvent_getAxisValue(e, AMOTION_EVENT_AXIS_LTRIGGER, 0), AMotionEvent_getAxisValue(e, AMOTION_EVENT_AXIS_HAT_X, 0),
	    AMotionEvent_getToolType(e, 0), now() - AMotionEvent_getEventTime(e) < 2000000000LL ? "ok" : "?");
	if (action == AMOTION_EVENT_ACTION_DOWN)
		red = red > 0.5f ? 0 : 1;
	return 1;
}

void android_main(struct android_app *a)
{
	app = a;
	tid = gettid();
	a->onAppCmd = on_cmd;
	a->onInputEvent = on_input;
	char text[64] = "";
	AAsset *f = AAssetManager_open(a->activity->assetManager, "nat.txt", AASSET_MODE_BUFFER);
	if (f) {
		AAsset_read(f, text, sizeof text - 1);
		AAsset_close(f);
	}
	say("start %s sdk %d data %s asset %s vm %s", sizeof(void *) == 8 ?
#ifdef __aarch64__
	    "arm64"
#else
	    "x86_64"
#endif
	    : "?", a->activity->sdkVersion, a->activity->internalDataPath && access(a->activity->internalDataPath, W_OK) == 0 ? "writable" : "?", strtok(text, "\n"),
	    a->activity->vm && a->activity->clazz ? "ok" : "?");
	chor = AChoreographer_getInstance();
	AChoreographer_registerRefreshRateCallback(chor, rate, NULL);
	for (;;) {
		struct android_poll_source *s = NULL;
		int ev;
		int r = ALooper_pollOnce(-1, NULL, &ev, (void **)&s);
		if (r >= 0 && s)
			s->process(a, s);
		if (a->destroyRequested) {
			say("destroyed");
			AChoreographer_unregisterRefreshRateCallback(chor, rate, NULL);
			return;
		}
	}
}
