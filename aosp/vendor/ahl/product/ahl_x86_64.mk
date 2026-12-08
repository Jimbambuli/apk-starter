# aosp_x86_64 (build/make/target/product/aosp_x86_64.mk) with 64-bit code only, as aosp_64bitonly_x86_64 makes it
# (core_64_bit_only.mk), on a board without TARGET_2ND_ARCH (ahl_x86_64/BoardConfig.mk). The runtime has no 32-bit
# processes; the device build's x86 variants were a fifth of the build's steps.
PRODUCT_USE_DYNAMIC_PARTITIONS := true
$(call inherit-product, $(SRC_TARGET_DIR)/product/core_64_bit_only.mk)
$(call inherit-product, $(SRC_TARGET_DIR)/product/generic_system.mk)
PRODUCT_ENFORCE_ARTIFACT_PATH_REQUIREMENTS := relaxed
$(call inherit-product, $(SRC_TARGET_DIR)/product/handheld_system_ext.mk)
$(call inherit-product, $(SRC_TARGET_DIR)/product/telephony_system_ext.mk)
$(call inherit-product, packages/modules/Virtualization/apex/product_packages.mk)
$(call inherit-product, $(SRC_TARGET_DIR)/product/aosp_product.mk)
$(call inherit-product, $(SRC_TARGET_DIR)/board/generic_x86_64/device.mk)
AB_OTA_UPDATER := true
AB_OTA_PARTITIONS ?= system
MODULE_BUILD_FROM_SOURCE ?= true
$(call inherit-product, $(SRC_TARGET_DIR)/product/gsi_release.mk)
PRODUCT_ARTIFACT_PATH_REQUIREMENT_ALLOWED_LIST += root/init.zygote64.rc
PRODUCT_NAME := ahl_x86_64
PRODUCT_DEVICE := ahl_x86_64
PRODUCT_BRAND := Android
PRODUCT_MODEL := AOSP on x86_64
PRODUCT_NO_BIONIC_PAGE_SIZE_MACRO := true

# AHL's device: fixed values that init's property loading reads from build.prop (broker/device-world.sh), as a device's
# product sets them. Vendor side: no kernel binder, no HIDL, ashmem over memfd, logd without kernel log and audit readers
# (no CAP_SYSLOG/AUDIT_CONTROL, logd main.cpp:91-106); graphics (AHL draft 7.2 §11): buffers from minigbm (memfd + udmabuf;
# Mesa finds them through its gralloc0 module), GLES over ANGLE, Vulkan from Mesa's Venus over vtest to the process's own
# render server at /dev/socket/venus (Mesa reads VN_DEBUG and VTEST_SOCKET_NAME from vendor.mesa.*, os_misc.c; broker/box.sh
# hal), composer3 (ranchu) with the Wayland bridge as its frame composer (AHL draft 7.2 §8: every task a window of the desktop) on
# the no-op display finder's display (720x1280); the bridge's sockets to the broker in /dev/socket/desktop: the seat's input to
# the input reader on AHL's event source (vendor/ahl/input, §9) and the desktop's actions on a task (ahl.DesktopTasks);
# Codec2 through AIDL, its linear blocks from gralloc as BLOB buffers (debug.stagefright.c2-poolmask: ION, BUFFERQUEUE and
# BLOB, C2PlatformSupport.h), not from a DMA-BUF heap, which the sandboxes do not have; the audio HAL's vendor extension (AHL's audio HAL, as cuttlefish).
PRODUCT_VENDOR_PROPERTIES += \
    sys.use_memfd=true \
    ro.ahl.memfd_without_ashmem=true \
    hwservicemanager.disabled=true \
    ro.logd.kernel=false \
    ro.logd.auditd=false \
    ro.hardware.gralloc=minigbm \
    ro.hardware.egl=angle \
    ro.hardware.vulkan=virtio \
    debug.renderengine.backend=skiaglthreaded \
    vendor.mesa.vn.debug=vtest \
    vendor.mesa.vtest.socket.name=/dev/socket/venus \
    ro.vendor.hwcomposer.mode=wayland \
    ro.vendor.hwcomposer.display_finder_mode=noop \
    ro.vendor.hwcomposer.wayland.tasks=/dev/socket/desktop/tasks \
    ro.input.event_hub_library=libahl_eventhub.so \
    ro.input.event_hub_socket=/dev/socket/desktop/input \
    media.c2.hal.selection=aidl \
    debug.stagefright.c2-poolmask=851968 \
    ro.audio.ihaladaptervendorextension_enabled=true
# the device's heap sizes (as phone-xhdpi-*-dalvik-heap.mk set them on a device)
PRODUCT_VENDOR_PROPERTIES += \
    dalvik.vm.heapstartsize=8m \
    dalvik.vm.heapgrowthlimit=192m \
    dalvik.vm.heapsize=512m \
    dalvik.vm.heaptargetutilization=0.75 \
    dalvik.vm.heapminfree=512k \
    dalvik.vm.heapmaxfree=8m
# Product side (the desktop): the apps' zygotes (AOSP's, one in each app's sandbox, box.sh appzygote): no GL preload (each app
# process has a render server of its own), no app data isolation by mounts (the sandbox shows the app only its own data);
# PinnerService keeps the WebView provider out of locked memory (the sandbox's RLIMIT_MEMLOCK is the desktop's: mlock of its
# 20 MB fails, SystemImpl.pinWebviewIfRequired then ends the provider's preparation)
PRODUCT_PRODUCT_PROPERTIES += \
    ro.zygote.disable_gl_preload=true \
    persist.zygote.app_data_isolation=false \
    persist.sys.vold_app_data_isolation_enabled=false \
    pinner.pin_webview_size=0
