/* hosthw.c: what the broker's HostHardware asks the desktop's own libraries at its start, for the system features that
 * Android devices declare in their permission files (PackageManagerService reads them once):
 *   nVulkan     the Vulkan devices as apps see them (the system loader, libvulkan.so.1; apps take the same one through
 *               native/vulkan_android.c): of the best device, as CTS VulkanFeaturesTest.getBestDevice picks it, the
 *               hardware level (determineHardwareLevel), compute level (determineHardwareCompute) and its apiVersion
 *   nSeatTouch  a Wayland seat with touch (wl_seat.capabilities), for the multitouch features
 * The libraries are opened here, not linked; without them (or without a device or a compositor) the answer is null or
 * false, as on a device without Vulkan or touchscreen. */
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

static int32_t hardware_level(const VkPhysicalDeviceFeatures *f)
{
	if (!f->textureCompressionETC2) return -1;
	if (!f->fullDrawIndexUint32 || !f->imageCubeArray || !f->independentBlend || !f->geometryShader || !f->tessellationShader ||
	    !f->sampleRateShading || !f->textureCompressionASTC_LDR || !f->fragmentStoresAndAtomics || !f->shaderImageGatherExtended ||
	    !f->shaderUniformBufferArrayDynamicIndexing || !f->shaderSampledImageArrayDynamicIndexing)
		return 0;
	return 1;
}

/* {level, compute, apiVersion} of the best device, or null without a Vulkan device */
JNIEXPORT jintArray JNICALL Java_probe_HostHardware_nVulkan(JNIEnv *env, jclass c)
{
	void *h = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
	if (!h) return NULL;
	PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(h, "vkGetInstanceProcAddr");
	PFN_vkCreateInstance create = gipa ? (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance") : NULL;
	VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1};
	VkInstanceCreateInfo ci = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app};
	VkInstance in;
	jintArray out = NULL;
	if (!create || create(&ci, NULL, &in) != VK_SUCCESS) { dlclose(h); return NULL; }
	PFN_vkEnumeratePhysicalDevices list = (PFN_vkEnumeratePhysicalDevices)gipa(in, "vkEnumeratePhysicalDevices");
	PFN_vkGetPhysicalDeviceProperties props = (PFN_vkGetPhysicalDeviceProperties)gipa(in, "vkGetPhysicalDeviceProperties");
	PFN_vkGetPhysicalDeviceFeatures feats = (PFN_vkGetPhysicalDeviceFeatures)gipa(in, "vkGetPhysicalDeviceFeatures");
	PFN_vkGetPhysicalDeviceFeatures2 feats2 = (PFN_vkGetPhysicalDeviceFeatures2)gipa(in, "vkGetPhysicalDeviceFeatures2");
	PFN_vkDestroyInstance destroy = (PFN_vkDestroyInstance)gipa(in, "vkDestroyInstance");
	uint32_t n = 0;
	VkPhysicalDevice *d = NULL;
	if (list && props && feats && list(in, &n, NULL) == VK_SUCCESS && n && (d = calloc(n, sizeof *d)) && list(in, &n, d) >= 0) {
		int32_t best[3] = {-1, -1, -1}, found = 0;
		for (uint32_t i = 0; i < n; i++) {
			VkPhysicalDeviceProperties p;
			VkPhysicalDeviceFeatures f;
			props(d[i], &p); feats(d[i], &f);
			/* vkjson: variablePointersFeatures of a device with 1.1 */
			VkPhysicalDeviceVariablePointersFeatures vp = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VARIABLE_POINTERS_FEATURES};
			VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &vp};
			if (feats2 && p.apiVersion >= VK_API_VERSION_1_1) feats2(d[i], &f2);
			int32_t level = hardware_level(&f);
			int32_t compute = vp.variablePointers && p.limits.maxPerStageDescriptorStorageBuffers >= 16 ? 0 : -1;
			int32_t version = (int32_t)p.apiVersion;
			if (level >= best[0] && compute >= best[1] && version >= best[2]) {
				best[0] = level; best[1] = compute; best[2] = version; found = 1;
			}
		}
		if (found && (out = (*env)->NewIntArray(env, 3))) (*env)->SetIntArrayRegion(env, out, 0, 3, (const jint *)best);
	}
	free(d);
	if (destroy) destroy(in, NULL);
	dlclose(h);
	return out;
}

/* libwayland-client, the little of its ABI used here (wayland-client-core.h, wayland-util.h) */
struct wl_interface { const char *name; int32_t version; int32_t method_count; const void *methods; int32_t event_count; const void *events; };
struct seats { void *registry, *(*marshal)(void *, uint32_t, const struct wl_interface *, uint32_t, uint32_t, ...);
	int32_t (*listen)(void *, void (**)(void), void *); const struct wl_interface *seat; uint32_t caps; };
#define WL_SEAT_CAPABILITY_TOUCH 4

static void seat_caps(void *data, void *seat, uint32_t caps) { ((struct seats *)data)->caps |= caps; }
static void (*seat_listener[])(void) = {(void (*)(void))seat_caps};
static void global(void *data, void *registry, uint32_t name, const char *iface, uint32_t version)
{
	struct seats *s = data;
	if (strcmp(iface, "wl_seat")) return;
	/* wl_registry.bind (opcode 0) at version 1: only the capabilities event */
	void *seat = s->marshal(registry, 0, s->seat, 1, 0, name, s->seat->name, 1, NULL);
	if (seat) s->listen(seat, seat_listener, s);
}
static void global_remove(void *data, void *registry, uint32_t name) {}
static void (*registry_listener[])(void) = {(void (*)(void))global, (void (*)(void))global_remove};

JNIEXPORT jboolean JNICALL Java_probe_HostHardware_nSeatTouch(JNIEnv *env, jclass c)
{
	void *h = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
	if (!h) return JNI_FALSE;
	void *(*connect)(const char *) = dlsym(h, "wl_display_connect");
	void (*disconnect)(void *) = dlsym(h, "wl_display_disconnect");
	int32_t (*roundtrip)(void *) = dlsym(h, "wl_display_roundtrip");
	const struct wl_interface *registry = dlsym(h, "wl_registry_interface");
	struct seats s = {.marshal = dlsym(h, "wl_proxy_marshal_flags"), .listen = dlsym(h, "wl_proxy_add_listener"),
			  .seat = dlsym(h, "wl_seat_interface")};
	void *dpy = connect && disconnect && roundtrip && registry && s.marshal && s.listen && s.seat ? connect(NULL) : NULL;
	if (dpy) {
		/* wl_display.get_registry (opcode 1) */
		s.registry = s.marshal(dpy, 1, registry, 1, 0, NULL);
		if (s.registry && s.listen(s.registry, registry_listener, &s) == 0) { roundtrip(dpy); roundtrip(dpy); }
		disconnect(dpy);
	}
	dlclose(h);
	return (s.caps & WL_SEAT_CAPABILITY_TOUCH) ? JNI_TRUE : JNI_FALSE;
}
