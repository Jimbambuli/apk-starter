/* libvulkan.so of apps (data/bionic-wegc.cfg): the system Vulkan loader with Android's WSI on top.
 * Android apps create their surface with VK_KHR_android_surface from an ANativeWindow. The Linux loader rejects that
 * extension outright (unsupported platform WSI, even if a layer offers it), so this library, which apps link instead of
 * Android's libvulkan, does it in front of the loader:
 *   vkEnumerateInstanceExtensionProperties  adds VK_KHR_android_surface (when the driver has VK_KHR_wayland_surface)
 *   vkCreateInstance                        asks the loader for VK_KHR_wayland_surface (+ VK_KHR_surface) instead
 *   vkCreateAndroidSurfaceKHR               the wl_surface of the layer that shows the window (a SurfaceView's, an
 *                                           activity's own surface: vendor/weg-c/composer); the display is libwlwin's
 *   vkGetPhysicalDeviceSurfaceCapabilitiesKHR  currentExtent = the window size, as Android's WSI reports it (Wayland
 *                                           leaves it to the client: 0xFFFFFFFF)
 *   vkGetInstanceProcAddr                   these functions by name
 * Everything else comes from the loader (libvulkan.so.1, NEEDED). */
#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_WAYLAND_KHR
#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <system/window.h>
#include <vulkan/vulkan.h>

PFN_vkVoidFunction wegc_vk_ahb_proc(const char *n, int device);   /* vulkan_ahb.c */
#define API __attribute__((visibility("default")))

void *wegc_vk_loader(const char *name)
{
	static void *h;
	if (!h) h = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_GLOBAL);
	return h ? dlsym(h, name) : NULL;
}
#define REAL(T, n) static T real_##n; if (!real_##n) real_##n = (T)wegc_vk_loader(#n)

/* our surfaces and their windows */
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static struct { VkSurfaceKHR s; ANativeWindow *w; } surf[64];
static ANativeWindow *window_of(VkSurfaceKHR s)
{
	ANativeWindow *w = NULL;
	pthread_mutex_lock(&mu);
	for (int i = 0; i < 64 && !w; i++) if (surf[i].s == s) w = surf[i].w;
	pthread_mutex_unlock(&mu);
	return w;
}

API VkResult vkEnumerateInstanceExtensionProperties(const char *layer, uint32_t *n, VkExtensionProperties *p)
{
	REAL(PFN_vkEnumerateInstanceExtensionProperties, vkEnumerateInstanceExtensionProperties);
	if (layer) return real_vkEnumerateInstanceExtensionProperties(layer, n, p);
	uint32_t m = 0;
	VkResult r = real_vkEnumerateInstanceExtensionProperties(NULL, &m, NULL);
	if (r != VK_SUCCESS) return r;
	VkExtensionProperties *all = calloc(m + 1, sizeof *all);
	r = real_vkEnumerateInstanceExtensionProperties(NULL, &m, all);
	int wayland = 0;
	for (uint32_t i = 0; i < m; i++) wayland |= !strcmp(all[i].extensionName, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME);
	if (wayland) { snprintf(all[m].extensionName, sizeof all[m].extensionName, "%s", VK_KHR_ANDROID_SURFACE_EXTENSION_NAME); all[m++].specVersion = 6; }
	if (!p) *n = m;
	else { uint32_t k = *n < m ? *n : m; memcpy(p, all, k * sizeof *p); r = k < m ? VK_INCOMPLETE : r; *n = k; }
	free(all);
	return r;
}

API VkResult vkCreateInstance(const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *a, VkInstance *out)
{
	REAL(PFN_vkCreateInstance, vkCreateInstance);
	const char **ext = calloc(ci->enabledExtensionCount + 2, sizeof *ext);
	uint32_t n = 0; int android = 0, wayland = 0, surface = 0;
	for (uint32_t i = 0; i < ci->enabledExtensionCount; i++) {
		const char *e = ci->ppEnabledExtensionNames[i];
		if (!strcmp(e, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME)) { android = 1; continue; }
		wayland |= !strcmp(e, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME); surface |= !strcmp(e, VK_KHR_SURFACE_EXTENSION_NAME);
		ext[n++] = e;
	}
	if (android && !wayland) ext[n++] = VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME;
	if (android && !surface) ext[n++] = VK_KHR_SURFACE_EXTENSION_NAME;
	VkInstanceCreateInfo c = *ci; c.enabledExtensionCount = n; c.ppEnabledExtensionNames = ext;
	VkResult r = real_vkCreateInstance(&c, a, out);
	free(ext);
	return r;
}

API VkResult vkCreateAndroidSurfaceKHR(VkInstance inst, const VkAndroidSurfaceCreateInfoKHR *ci, const VkAllocationCallbacks *a, VkSurfaceKHR *out)
{
	REAL(PFN_vkGetInstanceProcAddr, vkGetInstanceProcAddr);
	ANativeWindow *w = ci->window;
	void *rt = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
	struct wl_surface *(*surface_of)(ANativeWindow *) = rt ? (struct wl_surface *(*)(ANativeWindow *))dlsym(rt, "wegc_window_surface") : NULL;
	struct wl_surface *wls = w && w->common.magic == ANDROID_NATIVE_WINDOW_MAGIC && surface_of ? surface_of(w) : NULL;
	if (!wls) {
		fprintf(stderr, "wegc vulkan: vkCreateAndroidSurfaceKHR: window %p is no layer of this process\n", (void *)w);
		return VK_ERROR_NATIVE_WINDOW_IN_USE_KHR;
	}
	void *wlwin = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
	struct wl_display *(*display)(void) = wlwin ? (struct wl_display *(*)(void))dlsym(wlwin, "wlwin_display") : NULL;
	if (!display || !display()) return VK_ERROR_INITIALIZATION_FAILED;
	if (native_window_api_connect(w, NATIVE_WINDOW_API_EGL) != 0) return VK_ERROR_NATIVE_WINDOW_IN_USE_KHR;   /* as Android's WSI */
	VkWaylandSurfaceCreateInfoKHR wci = {VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR, NULL, 0, display(), wls};
	PFN_vkCreateWaylandSurfaceKHR create = (PFN_vkCreateWaylandSurfaceKHR)real_vkGetInstanceProcAddr(inst, "vkCreateWaylandSurfaceKHR");
	VkResult r = create ? create(inst, &wci, a, out) : VK_ERROR_EXTENSION_NOT_PRESENT;
	if (r == VK_SUCCESS) {
		w->common.incRef(&w->common);
		pthread_mutex_lock(&mu);
		for (int i = 0; i < 64; i++) if (!surf[i].s) { surf[i].s = *out; surf[i].w = w; break; }
		pthread_mutex_unlock(&mu);
		fprintf(stderr, "wegc vulkan: Android surface %p -> wl_surface %p\n", (void *)w, (void *)wci.surface);
	} else native_window_api_disconnect(w, NATIVE_WINDOW_API_EGL);
	return r;
}

API void vkDestroySurfaceKHR(VkInstance inst, VkSurfaceKHR s, const VkAllocationCallbacks *a)
{
	REAL(PFN_vkDestroySurfaceKHR, vkDestroySurfaceKHR);
	real_vkDestroySurfaceKHR(inst, s, a);
	ANativeWindow *w = NULL;
	pthread_mutex_lock(&mu);
	for (int i = 0; i < 64; i++) if (s && surf[i].s == s) { w = surf[i].w; surf[i].s = 0; }
	pthread_mutex_unlock(&mu);
	if (w) { native_window_api_disconnect(w, NATIVE_WINDOW_API_EGL); w->common.decRef(&w->common); }
}

API VkResult vkGetPhysicalDeviceSurfaceCapabilitiesKHR(VkPhysicalDevice pd, VkSurfaceKHR s, VkSurfaceCapabilitiesKHR *c)
{
	REAL(PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR, vkGetPhysicalDeviceSurfaceCapabilitiesKHR);
	VkResult r = real_vkGetPhysicalDeviceSurfaceCapabilitiesKHR(pd, s, c);
	ANativeWindow *w = window_of(s);
	int width = 0, height = 0;
	if (r == VK_SUCCESS && w && w->query(w, NATIVE_WINDOW_WIDTH, &width) == 0 && w->query(w, NATIVE_WINDOW_HEIGHT, &height) == 0
	    && width > 0 && height > 0) {
		c->currentExtent.width = width; c->currentExtent.height = height;
	}
	return r;
}

/* vkGetImageSubresourceLayout2EXT, a name of Android's libvulkan (its trampoline calls the device's function), which the
 * system loader does not export: the device's function under the name of the extension the app enabled
 * (VK_EXT_host_image_copy, VK_EXT_image_compression_control), of VK_KHR_maintenance5 or of Vulkan 1.4 (the same one) */
API void vkGetImageSubresourceLayout2EXT(VkDevice d, VkImage image, const VkImageSubresource2KHR *sub, VkSubresourceLayout2KHR *layout)
{
	static const char *const names[] = {"vkGetImageSubresourceLayout2EXT", "vkGetImageSubresourceLayout2KHR", "vkGetImageSubresourceLayout2"};
	for (uint32_t i = 0; i < sizeof names / sizeof *names; i++) {
		PFN_vkGetImageSubresourceLayout2EXT f = (PFN_vkGetImageSubresourceLayout2EXT)vkGetDeviceProcAddr(d, names[i]);
		if (f) { f(d, image, sub, layout); return; }
	}
}

API PFN_vkVoidFunction vkGetInstanceProcAddr(VkInstance inst, const char *n)
{
	REAL(PFN_vkGetInstanceProcAddr, vkGetInstanceProcAddr);
#define OWN(f) if (!strcmp(n, #f)) return (PFN_vkVoidFunction)f
	OWN(vkEnumerateInstanceExtensionProperties); OWN(vkCreateInstance); OWN(vkCreateAndroidSurfaceKHR);
	OWN(vkGetDeviceProcAddr); OWN(vkDestroySurfaceKHR); OWN(vkGetPhysicalDeviceSurfaceCapabilitiesKHR); OWN(vkGetInstanceProcAddr);
	PFN_vkVoidFunction f = wegc_vk_ahb_proc(n, 0);
	return f ? f : real_vkGetInstanceProcAddr(inst, n);
}
