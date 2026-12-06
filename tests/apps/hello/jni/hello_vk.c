/* Vulkan test of io.github.jimbambuli.ahl.hello (Vk activity): Android WSI on the SurfaceView's window (VK_KHR_android_surface), 30
 * frames cleared to changing colours and presented; returns "vulkan DEVICE WxH N frames" or what failed. */
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/native_window_jni.h>
#include <jni.h>
#include <stdio.h>
#include <vulkan/vulkan.h>

#define CK(x) do { VkResult r_ = (x); if (r_ != VK_SUCCESS) { snprintf(out, sizeof out, "vulkan failed: %s = %d", #x, r_); goto done; } } while (0)

JNIEXPORT jstring JNICALL Java_io_github_jimbambuli_ahl_hello_Native_vulkan(JNIEnv *env, jclass c, jobject surface)
{
	(void)c;
	static char out[256];
	ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
	VkInstance inst = VK_NULL_HANDLE; VkDevice dev = VK_NULL_HANDLE; VkSurfaceKHR surf = VK_NULL_HANDLE;
	VkSwapchainKHR sc = VK_NULL_HANDLE; int frames = 0;
	snprintf(out, sizeof out, "vulkan: no window");
	if (!win) return (*env)->NewStringUTF(env, out);
	const char *iext[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
	VkApplicationInfo ai = {VK_STRUCTURE_TYPE_APPLICATION_INFO, NULL, "hello", 1, NULL, 0, VK_API_VERSION_1_1};
	VkInstanceCreateInfo ici = {VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, NULL, 0, &ai, 0, NULL, 2, iext};
	CK(vkCreateInstance(&ici, NULL, &inst));
	VkAndroidSurfaceCreateInfoKHR sci = {VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR, NULL, 0, win};
	CK(vkCreateAndroidSurfaceKHR(inst, &sci, NULL, &surf));
	uint32_t n = 1; VkPhysicalDevice pd;
	vkEnumeratePhysicalDevices(inst, &n, &pd);
	if (n == 0) { snprintf(out, sizeof out, "vulkan: no device"); goto done; }
	VkPhysicalDeviceProperties props; vkGetPhysicalDeviceProperties(pd, &props);
	uint32_t qf = 0, nq = 0; VkQueueFamilyProperties qp[16];
	vkGetPhysicalDeviceQueueFamilyProperties(pd, &nq, NULL); if (nq > 16) nq = 16;
	vkGetPhysicalDeviceQueueFamilyProperties(pd, &nq, qp);
	for (qf = 0; qf < nq; qf++) { VkBool32 ok = 0; vkGetPhysicalDeviceSurfaceSupportKHR(pd, qf, surf, &ok); if (ok && (qp[qf].queueFlags & VK_QUEUE_GRAPHICS_BIT)) break; }
	if (qf == nq) { snprintf(out, sizeof out, "vulkan: no present queue"); goto done; }
	float prio = 1; const char *dext[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
	VkDeviceQueueCreateInfo qci = {VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, NULL, 0, qf, 1, &prio};
	VkDeviceCreateInfo dci = {VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, NULL, 0, 1, &qci, 0, NULL, 1, dext, NULL};
	CK(vkCreateDevice(pd, &dci, NULL, &dev));
	VkQueue q; vkGetDeviceQueue(dev, qf, 0, &q);
	VkSurfaceCapabilitiesKHR caps; CK(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(pd, surf, &caps));
	uint32_t nf = 1; VkSurfaceFormatKHR fmt; vkGetPhysicalDeviceSurfaceFormatsKHR(pd, surf, &nf, &fmt);
	VkSwapchainCreateInfoKHR swci = {VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR, NULL, 0, surf,
		caps.minImageCount < 2 ? 2 : caps.minImageCount, fmt.format, fmt.colorSpace, caps.currentExtent, 1,
		VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, NULL,
		caps.currentTransform, VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR, VK_PRESENT_MODE_FIFO_KHR, VK_TRUE, VK_NULL_HANDLE};
	CK(vkCreateSwapchainKHR(dev, &swci, NULL, &sc));
	uint32_t ni = 8; VkImage img[8]; vkGetSwapchainImagesKHR(dev, sc, &ni, img);
	VkCommandPoolCreateInfo pci = {VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, NULL, VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, qf};
	VkCommandPool pool; CK(vkCreateCommandPool(dev, &pci, NULL, &pool));
	VkCommandBufferAllocateInfo cai = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, NULL, pool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
	VkCommandBuffer cb; CK(vkAllocateCommandBuffers(dev, &cai, &cb));
	VkSemaphoreCreateInfo semi = {VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, NULL, 0};
	VkSemaphore acq, done_; vkCreateSemaphore(dev, &semi, NULL, &acq); vkCreateSemaphore(dev, &semi, NULL, &done_);
	VkFenceCreateInfo fi = {VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, NULL, 0}; VkFence fence; vkCreateFence(dev, &fi, NULL, &fence);
	VkImageSubresourceRange rng = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
	for (frames = 0; frames < 30; frames++) {
		uint32_t i; CK(vkAcquireNextImageKHR(dev, sc, UINT64_MAX, acq, VK_NULL_HANDLE, &i));
		VkCommandBufferBeginInfo bi = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, NULL, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, NULL};
		vkResetCommandBuffer(cb, 0); vkBeginCommandBuffer(cb, &bi);
		VkImageMemoryBarrier b1 = {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, NULL, 0, VK_ACCESS_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
			VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, img[i], rng};
		vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &b1);
		VkClearColorValue col = {{1.0f, frames / 29.0f, 0.0f, 1.0f}};
		vkCmdClearColorImage(cb, img[i], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &col, 1, &rng);
		VkImageMemoryBarrier b2 = b1; b2.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT; b2.dstAccessMask = 0;
		b2.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL; b2.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
		vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, NULL, 0, NULL, 1, &b2);
		vkEndCommandBuffer(cb);
		VkPipelineStageFlags ws = VK_PIPELINE_STAGE_TRANSFER_BIT;
		VkSubmitInfo si = {VK_STRUCTURE_TYPE_SUBMIT_INFO, NULL, 1, &acq, &ws, 1, &cb, 1, &done_};
		CK(vkQueueSubmit(q, 1, &si, fence));
		VkPresentInfoKHR pi = {VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, NULL, 1, &done_, 1, &sc, &i, NULL};
		CK(vkQueuePresentKHR(q, &pi));
		vkWaitForFences(dev, 1, &fence, VK_TRUE, UINT64_MAX); vkResetFences(dev, 1, &fence);
	}
	snprintf(out, sizeof out, "vulkan %s %ux%u %d frames", props.deviceName, caps.currentExtent.width, caps.currentExtent.height, frames);
done:
	if (dev) { vkDeviceWaitIdle(dev); if (sc) vkDestroySwapchainKHR(dev, sc, NULL); }
	/* device objects are left to the process (test) */
	if (surf) vkDestroySurfaceKHR(inst, surf, NULL);
	ANativeWindow_release(win);
	return (*env)->NewStringUTF(env, out);
}
