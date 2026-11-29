/* Link-time stand-ins for the NDK's libvulkan.so and libandroid.so (as the NDK stub libraries): only the names matter. */
#define S(n) void n(void) {}
#ifdef STUB_ANDROID
S(ANativeWindow_fromSurface) S(ANativeWindow_release)
#else
S(vkCreateInstance) S(vkCreateAndroidSurfaceKHR) S(vkEnumeratePhysicalDevices) S(vkGetPhysicalDeviceProperties)
S(vkGetPhysicalDeviceQueueFamilyProperties) S(vkGetPhysicalDeviceSurfaceSupportKHR) S(vkCreateDevice) S(vkGetDeviceQueue)
S(vkGetPhysicalDeviceSurfaceCapabilitiesKHR) S(vkGetPhysicalDeviceSurfaceFormatsKHR) S(vkCreateSwapchainKHR)
S(vkGetSwapchainImagesKHR) S(vkCreateCommandPool) S(vkAllocateCommandBuffers) S(vkCreateSemaphore) S(vkCreateFence)
S(vkAcquireNextImageKHR) S(vkResetCommandBuffer) S(vkBeginCommandBuffer) S(vkCmdPipelineBarrier) S(vkCmdClearColorImage)
S(vkEndCommandBuffer) S(vkQueueSubmit) S(vkQueuePresentKHR) S(vkWaitForFences) S(vkResetFences) S(vkDeviceWaitIdle)
S(vkDestroySwapchainKHR) S(vkDestroySurfaceKHR)
#endif
