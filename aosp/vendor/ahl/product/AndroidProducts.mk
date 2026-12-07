# The product the runtime is built from: aosp_x86_64 without the second (32-bit) architecture.
PRODUCT_MAKEFILES := $(LOCAL_DIR)/ahl_x86_64.mk
COMMON_LUNCH_CHOICES := ahl_x86_64-bp4a-userdebug
