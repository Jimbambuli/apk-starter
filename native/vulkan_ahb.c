/* VK_ANDROID_external_memory_android_hardware_buffer on the desktop's Vulkan, part of libwegc_vulkan: the buffers of
 * vendor/weg-c/gralloc are linear dmabufs, so to the driver they are VK_EXT_external_memory_dma_buf with
 * VK_EXT_image_drm_format_modifier. What an app passes of the Android extension (also in pNext chains) is translated here;
 * what the driver does not know of it in a chain it skips. */
#define VK_USE_PLATFORM_ANDROID_KHR
#include <dlfcn.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <android/hardware_buffer.h>
#include <vulkan/vulkan.h>

#include "wegc_gralloc.h"

#define API __attribute__((visibility("default")))
#define HWB VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID
#define DMA VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT

void *wegc_vk_loader(const char *name);   /* vulkan_android.c */
#define REAL(n) static PFN_##n real; if (!real) real = (PFN_##n)wegc_vk_loader(#n)

static struct {
	int (*allocate)(const AHardwareBuffer_Desc *, AHardwareBuffer **);
	void (*acquire)(AHardwareBuffer *), (*release)(AHardwareBuffer *);
	const native_handle_t *(*handle)(const AHardwareBuffer *);
} ahb;
static pthread_once_t once = PTHREAD_ONCE_INIT;
static void ahb_init(void)
{
	void *l = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
	if (!l) return;
	ahb.allocate = dlsym(l, "AHardwareBuffer_allocate"); ahb.acquire = dlsym(l, "AHardwareBuffer_acquire");
	ahb.release = dlsym(l, "AHardwareBuffer_release"); ahb.handle = dlsym(l, "AHardwareBuffer_getNativeHandle");
}
static int ahb_ok(void) { pthread_once(&once, ahb_init); return ahb.allocate && ahb.acquire && ahb.release && ahb.handle; }

/* formats: of Vulkan's table for the extension; for the YUV ones the external format is the VkFormat, too */
static const struct { uint32_t ahb; VkFormat vk; } formats[] = {
	{AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM}, {AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM, VK_FORMAT_R8G8B8A8_UNORM},
	{AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM, VK_FORMAT_R5G6B5_UNORM_PACK16}, {AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT, VK_FORMAT_R16G16B16A16_SFLOAT},
	{AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM, VK_FORMAT_A2B10G10R10_UNORM_PACK32}, {AHARDWAREBUFFER_FORMAT_R8_UNORM, VK_FORMAT_R8_UNORM},
	{AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420, VK_FORMAT_G8_B8R8_2PLANE_420_UNORM}, {0x36 /* P010 */, VK_FORMAT_G10X6_B10X6R10X6_2PLANE_420_UNORM_3PACK16},
	/* IMPLEMENTATION_DEFINED (AIMAGE_FORMAT_PRIVATE, e.g. camera streams): the allocator makes it RGBA 8888 */
	{0x22, VK_FORMAT_R8G8B8A8_UNORM},
};
static VkFormat vk_of(uint32_t f) { for (size_t i = 0; i < sizeof formats / sizeof *formats; i++) if (formats[i].ahb == f) return formats[i].vk; return VK_FORMAT_UNDEFINED; }
static uint32_t ahb_of(VkFormat f)
{
	if (f == VK_FORMAT_R8G8B8A8_SRGB) f = VK_FORMAT_R8G8B8A8_UNORM;
	for (size_t i = 0; i < sizeof formats / sizeof *formats; i++) if (formats[i].vk == f) return formats[i].ahb;
	return 0;
}
static const wegc_buffer *buffer_of(const AHardwareBuffer *b, int *fd)
{
	const native_handle_t *h = ahb_ok() && b ? ahb.handle(b) : NULL;
	const wegc_buffer *w = wegc_buffer_of(h);
	if (!w || !w->dmabuf || w->modifier) return NULL;
	*fd = wegc_buffer_fd(h);
	return w;
}
static uint64_t ahb_usage(VkImageUsageFlags u)
{
	uint64_t r = 0;
	if (u & (VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT)) r |= AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
	if (u & (VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT)) r |= AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER;
	return r ? r : AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
}
static const void *find(const void *chain, VkStructureType t)
{
	for (const VkBaseInStructure *s = chain; s; s = s->pNext) if (s->sType == t) return s;
	return NULL;
}

/* devices with the extension, their images with such memory, their memory */
struct image { struct image *next; VkImage i; VkFormat f; VkExtent3D e; VkImageUsageFlags usage; };
struct memory { struct memory *next; VkDeviceMemory m; AHardwareBuffer *b; };
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static VkDevice devices[16];
static struct image *images;
static struct memory *memories;
static int enabled(VkDevice d) { int r = 0; pthread_mutex_lock(&mu); for (int i = 0; i < 16; i++) r |= devices[i] == d; pthread_mutex_unlock(&mu); return r; }
static int image_of(VkImage i, struct image *out)
{
	int r = 0;
	pthread_mutex_lock(&mu);
	for (struct image *x = images; x && !r; x = x->next) if (x->i == i) { *out = *x; r = 1; }
	pthread_mutex_unlock(&mu);
	return r;
}

static const char *const needs[] = {VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME, VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME,
                                    VK_EXT_IMAGE_DRM_FORMAT_MODIFIER_EXTENSION_NAME, VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME};
static int has(VkExtensionProperties *p, uint32_t n, const char *name) { for (uint32_t i = 0; i < n; i++) if (!strcmp(p[i].extensionName, name)) return 1; return 0; }

API VkResult vkEnumerateDeviceExtensionProperties(VkPhysicalDevice pd, const char *layer, uint32_t *n, VkExtensionProperties *p)
{
	REAL(vkEnumerateDeviceExtensionProperties);
	if (layer || !ahb_ok()) return real(pd, layer, n, p);
	uint32_t m = 0;
	VkResult r = real(pd, NULL, &m, NULL);
	if (r != VK_SUCCESS) return r;
	VkExtensionProperties *all = calloc(m + 2, sizeof *all);
	r = real(pd, NULL, &m, all);
	int ok = 1;
	for (size_t i = 0; i < sizeof needs / sizeof *needs - 1; i++) ok &= has(all, m, needs[i]);
	if (ok) { strcpy(all[m].extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME); all[m++].specVersion = 5; }
	if (!has(all, m, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME) && ok) { strcpy(all[m].extensionName, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME); all[m++].specVersion = 1; }
	if (!p) *n = m;
	else { uint32_t k = *n < m ? *n : m; memcpy(p, all, k * sizeof *p); r = k < m ? VK_INCOMPLETE : r; *n = k; }
	free(all);
	return r;
}

API VkResult vkCreateDevice(VkPhysicalDevice pd, const VkDeviceCreateInfo *ci, const VkAllocationCallbacks *a, VkDevice *out)
{
	REAL(vkCreateDevice);
	static PFN_vkEnumerateDeviceExtensionProperties list;
	int android = 0;
	for (uint32_t i = 0; i < ci->enabledExtensionCount; i++) android |= !strcmp(ci->ppEnabledExtensionNames[i], VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME);
	if (!android) return real(pd, ci, a, out);
	if (!list) list = (PFN_vkEnumerateDeviceExtensionProperties)wegc_vk_loader("vkEnumerateDeviceExtensionProperties");
	uint32_t m = 0;
	list(pd, NULL, &m, NULL);
	VkExtensionProperties *all = calloc(m + 1, sizeof *all);
	list(pd, NULL, &m, all);
	const char **ext = calloc(ci->enabledExtensionCount + 8, sizeof *ext);
	uint32_t n = 0;
	for (uint32_t i = 0; i < ci->enabledExtensionCount; i++) {
		const char *e = ci->ppEnabledExtensionNames[i];
		if (!strcmp(e, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME)) continue;
		if (!strcmp(e, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME) && !has(all, m, e)) continue;
		ext[n++] = e;
	}
	for (size_t i = 0; i < sizeof needs / sizeof *needs; i++) {
		int have = !has(all, m, needs[i]);
		for (uint32_t k = 0; k < n; k++) have |= !strcmp(ext[k], needs[i]);
		if (!have) ext[n++] = needs[i];
	}
	VkDeviceCreateInfo c = *ci; c.enabledExtensionCount = n; c.ppEnabledExtensionNames = ext;
	VkResult r = real(pd, &c, a, out);
	free(ext); free(all);
	if (r == VK_SUCCESS) { pthread_mutex_lock(&mu); for (int i = 0; i < 16; i++) if (!devices[i]) { devices[i] = *out; break; } pthread_mutex_unlock(&mu); }
	return r;
}
API void vkDestroyDevice(VkDevice d, const VkAllocationCallbacks *a)
{
	REAL(vkDestroyDevice);
	pthread_mutex_lock(&mu); for (int i = 0; i < 16; i++) if (d && devices[i] == d) devices[i] = NULL; pthread_mutex_unlock(&mu);
	real(d, a);
}

API VkResult vkGetAndroidHardwareBufferPropertiesANDROID(VkDevice d, const AHardwareBuffer *b, VkAndroidHardwareBufferPropertiesANDROID *p)
{
	REAL(vkGetDeviceProcAddr);
	int fd;
	const wegc_buffer *w = buffer_of(b, &fd);
	if (!w) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
	PFN_vkGetMemoryFdPropertiesKHR get = (PFN_vkGetMemoryFdPropertiesKHR)real(d, "vkGetMemoryFdPropertiesKHR");
	VkMemoryFdPropertiesKHR fp = {VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR};
	VkResult r = get ? get(d, DMA, fd, &fp) : VK_ERROR_EXTENSION_NOT_PRESENT;
	if (r != VK_SUCCESS) return r;
	p->allocationSize = (VkDeviceSize)lseek(fd, 0, SEEK_END);
	p->memoryTypeBits = fp.memoryTypeBits;
	VkFormat f = vk_of(w->format);
	int yuv = w->planes > 1;
	VkComponentMapping swap = {VK_COMPONENT_SWIZZLE_B, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_IDENTITY}, same = {0};   /* NV21: Cr first */
	VkComponentMapping map = w->format == AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420 ? swap : same;
	for (VkBaseOutStructure *s = p->pNext; s; s = s->pNext) {
		VkFormatFeatureFlags features = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT
			| (yuv ? VK_FORMAT_FEATURE_MIDPOINT_CHROMA_SAMPLES_BIT : VK_FORMAT_FEATURE_TRANSFER_DST_BIT);
		if (w->usage & AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER) features |= VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT;
#define FILL(x) do { (x)->format = yuv ? VK_FORMAT_UNDEFINED : f; (x)->externalFormat = (uint64_t)f; (x)->formatFeatures = features; \
	(x)->samplerYcbcrConversionComponents = map; (x)->suggestedYcbcrModel = VK_SAMPLER_YCBCR_MODEL_CONVERSION_YCBCR_601; \
	(x)->suggestedYcbcrRange = VK_SAMPLER_YCBCR_RANGE_ITU_FULL; (x)->suggestedXChromaOffset = (x)->suggestedYChromaOffset = VK_CHROMA_LOCATION_MIDPOINT; } while (0)
		if (s->sType == VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID) FILL((VkAndroidHardwareBufferFormatPropertiesANDROID *)s);
		if (s->sType == VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_2_ANDROID) FILL((VkAndroidHardwareBufferFormatProperties2ANDROID *)s);
	}
	return VK_SUCCESS;
}

/* an image whose memory will be such a buffer: linear, with the pitch the allocator gives buffers of this size and format */
API VkResult vkCreateImage(VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *out)
{
	REAL(vkCreateImage);
	const VkExternalMemoryImageCreateInfo *x = find(ci->pNext, VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO);
	if (!x || !(x->handleTypes & HWB) || !enabled(d)) return real(d, ci, a, out);
	const VkExternalFormatANDROID *ef = find(ci->pNext, VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID);
	VkFormat f = ci->format != VK_FORMAT_UNDEFINED || !ef ? ci->format : (VkFormat)ef->externalFormat;
	AHardwareBuffer_Desc desc = {.width = ci->extent.width, .height = ci->extent.height, .layers = ci->arrayLayers, .format = ahb_of(f), .usage = ahb_usage(ci->usage)};
	AHardwareBuffer *probe = NULL;
	int fd;
	const wegc_buffer *w = desc.format && ahb_ok() && ahb.allocate(&desc, &probe) == 0 ? buffer_of(probe, &fd) : NULL;
	if (!w) { if (probe) ahb.release(probe); return VK_ERROR_FORMAT_NOT_SUPPORTED; }
	VkSubresourceLayout planes[WEGC_BUFFER_PLANES] = {{0}};
	uint32_t n = w->planes;
	for (uint32_t i = 0; i < n; i++) planes[i] = (VkSubresourceLayout){.offset = w->offset[i], .rowPitch = w->pitch[i]};
	ahb.release(probe);
	VkImageDrmFormatModifierExplicitCreateInfoEXT mod = {VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT, NULL, 0 /* linear */, n, planes};
	VkExternalMemoryImageCreateInfo ext = {VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, &mod, DMA};
	const void *list = find(ci->pNext, VK_STRUCTURE_TYPE_IMAGE_FORMAT_LIST_CREATE_INFO);
	VkImageFormatListCreateInfo fl;
	if (list) { fl = *(const VkImageFormatListCreateInfo *)list; fl.pNext = NULL; mod.pNext = &fl; }
	VkImageCreateInfo c = *ci;
	c.pNext = &ext; c.format = f; c.tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT; c.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
	VkResult r = real(d, &c, a, out);
	if (r == VK_SUCCESS) {
		struct image *i = calloc(1, sizeof *i);
		*i = (struct image){NULL, *out, f, ci->extent, ci->usage};
		pthread_mutex_lock(&mu); i->next = images; images = i; pthread_mutex_unlock(&mu);
	}
	return r;
}
API void vkDestroyImage(VkDevice d, VkImage i, const VkAllocationCallbacks *a)
{
	REAL(vkDestroyImage);
	pthread_mutex_lock(&mu);
	for (struct image **x = &images; *x && i; x = &(*x)->next) if ((*x)->i == i) { struct image *o = *x; *x = o->next; free(o); break; }
	pthread_mutex_unlock(&mu);
	real(d, i, a);
}
API VkResult vkCreateImageView(VkDevice d, const VkImageViewCreateInfo *ci, const VkAllocationCallbacks *a, VkImageView *out)
{
	REAL(vkCreateImageView);
	struct image i;
	VkImageViewCreateInfo c = *ci;
	if (ci->format == VK_FORMAT_UNDEFINED && image_of(ci->image, &i)) c.format = i.f;
	return real(d, &c, a, out);
}
static VkSamplerYcbcrConversionCreateInfo conversion(const VkSamplerYcbcrConversionCreateInfo *ci)
{
	VkSamplerYcbcrConversionCreateInfo c = *ci;
	const VkExternalFormatANDROID *ef = find(ci->pNext, VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID);
	if (c.format == VK_FORMAT_UNDEFINED && ef) c.format = (VkFormat)ef->externalFormat;
	return c;
}
API VkResult vkCreateSamplerYcbcrConversion(VkDevice d, const VkSamplerYcbcrConversionCreateInfo *ci, const VkAllocationCallbacks *a, VkSamplerYcbcrConversion *out)
{
	REAL(vkCreateSamplerYcbcrConversion);
	VkSamplerYcbcrConversionCreateInfo c = conversion(ci);
	return real(d, &c, a, out);
}
API VkResult vkCreateSamplerYcbcrConversionKHR(VkDevice d, const VkSamplerYcbcrConversionCreateInfo *ci, const VkAllocationCallbacks *a, VkSamplerYcbcrConversion *out)
{
	return vkCreateSamplerYcbcrConversion(d, ci, a, out);
}

/* a combined image sampler whose immutable sampler converts an external YUV format is one descriptor on Android; the
 * desktop's driver sees the multi-planar format and needs one per plane (up to 3): pools get room for that */
API VkResult vkCreateDescriptorPool(VkDevice d, const VkDescriptorPoolCreateInfo *ci, const VkAllocationCallbacks *a, VkDescriptorPool *out)
{
	REAL(vkCreateDescriptorPool);
	VkDescriptorPoolSize *s = calloc(ci->poolSizeCount + 1, sizeof *s);
	if (!s) return VK_ERROR_OUT_OF_HOST_MEMORY;
	for (uint32_t i = 0; i < ci->poolSizeCount; i++) {
		s[i] = ci->pPoolSizes[i];
		if (s[i].type == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER) s[i].descriptorCount *= 3;
	}
	VkDescriptorPoolCreateInfo c = *ci; c.pPoolSizes = s;
	VkResult r = real(d, &c, a, out);
	free(s);
	return r;
}

API VkResult vkAllocateMemory(VkDevice d, const VkMemoryAllocateInfo *ci, const VkAllocationCallbacks *a, VkDeviceMemory *out)
{
	REAL(vkAllocateMemory);
	const VkImportAndroidHardwareBufferInfoANDROID *imp = find(ci->pNext, VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID);
	const VkExportMemoryAllocateInfo *exp = find(ci->pNext, VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO);
	const VkMemoryDedicatedAllocateInfo *ded = find(ci->pNext, VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO);
	int export = exp && (exp->handleTypes & HWB);
	if (!enabled(d) || !ahb_ok() || ((!imp || !imp->buffer) && !export)) return real(d, ci, a, out);
	AHardwareBuffer *b = imp ? imp->buffer : NULL;
	if (b) ahb.acquire(b);
	else {
		struct image i;
		if (!ded || !image_of(ded->image, &i)) return VK_ERROR_FORMAT_NOT_SUPPORTED;   /* buffers: no GPU_DATA_BUFFER here */
		AHardwareBuffer_Desc desc = {.width = i.e.width, .height = i.e.height, .layers = 1, .format = ahb_of(i.f), .usage = ahb_usage(i.usage)};
		if (ahb.allocate(&desc, &b) != 0) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
	}
	int fd = -1;
	if (!buffer_of(b, &fd) || (fd = dup(fd)) < 0) { ahb.release(b); return VK_ERROR_INVALID_EXTERNAL_HANDLE; }
	VkMemoryDedicatedAllocateInfo dd = {VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
	VkImportMemoryFdInfoKHR fi = {VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR, NULL, DMA, fd};
	if (ded) { dd.image = ded->image; dd.buffer = ded->buffer; fi.pNext = &dd; }
	VkMemoryAllocateInfo c = *ci;
	c.pNext = &fi;
	c.allocationSize = (VkDeviceSize)lseek(fd, 0, SEEK_END);
	VkResult r = real(d, &c, a, out);
	if (r != VK_SUCCESS) { close(fd); ahb.release(b); return r; }
	struct memory *m = calloc(1, sizeof *m);
	*m = (struct memory){NULL, *out, b};
	pthread_mutex_lock(&mu); m->next = memories; memories = m; pthread_mutex_unlock(&mu);
	return r;
}
API void vkFreeMemory(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a)
{
	REAL(vkFreeMemory);
	struct memory *o = NULL;
	pthread_mutex_lock(&mu);
	for (struct memory **x = &memories; *x && m; x = &(*x)->next) if ((*x)->m == m) { o = *x; *x = o->next; break; }
	pthread_mutex_unlock(&mu);
	real(d, m, a);
	if (o) { ahb.release(o->b); free(o); }
}
API VkResult vkGetMemoryAndroidHardwareBufferANDROID(VkDevice d, const VkMemoryGetAndroidHardwareBufferInfoANDROID *info, AHardwareBuffer **out)
{
	(void)d;
	*out = NULL;
	pthread_mutex_lock(&mu);
	for (struct memory *x = memories; x && !*out; x = x->next) if (x->m == info->memory) ahb.acquire(*out = x->b);
	pthread_mutex_unlock(&mu);
	return *out ? VK_SUCCESS : VK_ERROR_OUT_OF_HOST_MEMORY;
}

API VkResult vkGetPhysicalDeviceImageFormatProperties2(VkPhysicalDevice pd, const VkPhysicalDeviceImageFormatInfo2 *in, VkImageFormatProperties2 *out)
{
	REAL(vkGetPhysicalDeviceImageFormatProperties2);
	const VkPhysicalDeviceExternalImageFormatInfo *x = find(in->pNext, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO);
	if (!x || x->handleType != HWB) return real(pd, in, out);
	if (!ahb_of(in->format)) return VK_ERROR_FORMAT_NOT_SUPPORTED;
	VkPhysicalDeviceImageDrmFormatModifierInfoEXT mod = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT, NULL, 0, VK_SHARING_MODE_EXCLUSIVE, 0, NULL};
	VkPhysicalDeviceExternalImageFormatInfo e = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO, &mod, DMA};
	VkPhysicalDeviceImageFormatInfo2 i = *in;
	i.pNext = &e; i.tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT;
	VkResult r = real(pd, &i, out);
	if (r != VK_SUCCESS) return r;
	for (VkBaseOutStructure *s = out->pNext; s; s = s->pNext) {
		if (s->sType == VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES)
			((VkExternalImageFormatProperties *)s)->externalMemoryProperties = (VkExternalMemoryProperties){
				VK_EXTERNAL_MEMORY_FEATURE_DEDICATED_ONLY_BIT | VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT | VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT, HWB, HWB};
		if (s->sType == VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_USAGE_ANDROID)
			((VkAndroidHardwareBufferUsageANDROID *)s)->androidHardwareBufferUsage = ahb_usage(in->usage);
	}
	return r;
}
API VkResult vkGetPhysicalDeviceImageFormatProperties2KHR(VkPhysicalDevice pd, const VkPhysicalDeviceImageFormatInfo2 *in, VkImageFormatProperties2 *out)
{
	return vkGetPhysicalDeviceImageFormatProperties2(pd, in, out);
}

/* by name (vulkan_android.c): the device's functions only for devices with the extension */
PFN_vkVoidFunction wegc_vk_ahb_proc(const char *n, int device)
{
#define OWN(f) if (!strcmp(n, #f)) return (PFN_vkVoidFunction)f
	if (!device) { OWN(vkEnumerateDeviceExtensionProperties); OWN(vkCreateDevice); OWN(vkGetPhysicalDeviceImageFormatProperties2); OWN(vkGetPhysicalDeviceImageFormatProperties2KHR); }
	OWN(vkDestroyDevice); OWN(vkGetAndroidHardwareBufferPropertiesANDROID); OWN(vkGetMemoryAndroidHardwareBufferANDROID); OWN(vkCreateImage); OWN(vkDestroyImage);
	OWN(vkCreateImageView); OWN(vkCreateSamplerYcbcrConversion); OWN(vkCreateSamplerYcbcrConversionKHR); OWN(vkCreateDescriptorPool); OWN(vkAllocateMemory); OWN(vkFreeMemory);
	return NULL;
}
API PFN_vkVoidFunction vkGetDeviceProcAddr(VkDevice d, const char *n)
{
	REAL(vkGetDeviceProcAddr);
	if (!strcmp(n, "vkGetDeviceProcAddr")) return (PFN_vkVoidFunction)vkGetDeviceProcAddr;
	PFN_vkVoidFunction f = enabled(d) ? wegc_vk_ahb_proc(n, 1) : NULL;
	return f ? f : real(d, n);
}
