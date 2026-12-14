# Vendor-only x86_64 product paired with the pinned official x86_64 Android CI
# system, system_ext, and product partitions.
PRODUCT_NAME := larksdroid_x86_64
PRODUCT_DEVICE := larksdroid_x86_64
PRODUCT_BRAND := LarksDroid
PRODUCT_MODEL := LarksDroid x86_64 cell
PRODUCT_MANUFACTURER := LarksDroid

PRODUCT_SOONG_NAMESPACES += vendor/larksdroid

$(call inherit-product, vendor/larksdroid/android/native-bridge/product.mk)

PRODUCT_BUILD_SYSTEM_IMAGE := false
PRODUCT_BUILD_SYSTEM_OTHER_IMAGE := false
PRODUCT_BUILD_SYSTEM_EXT_IMAGE := false
PRODUCT_BUILD_PRODUCT_IMAGE := false
PRODUCT_BUILD_ODM_IMAGE := false
PRODUCT_BUILD_VENDOR_IMAGE := true
PRODUCT_BUILD_VENDOR_DLKM_IMAGE := false
PRODUCT_BUILD_ODM_DLKM_IMAGE := false
PRODUCT_BUILD_SYSTEM_DLKM_IMAGE := false
PRODUCT_BUILD_CACHE_IMAGE := false
PRODUCT_BUILD_RAMDISK_IMAGE := false
PRODUCT_BUILD_USERDATA_IMAGE := false
PRODUCT_BUILD_RECOVERY_IMAGE := false
PRODUCT_BUILD_BOOT_IMAGE := false
PRODUCT_BUILD_INIT_BOOT_IMAGE := false
PRODUCT_BUILD_DEBUG_BOOT_IMAGE := false
PRODUCT_BUILD_VENDOR_BOOT_IMAGE := false
PRODUCT_BUILD_VENDOR_KERNEL_BOOT_IMAGE := false
PRODUCT_BUILD_DEBUG_VENDOR_BOOT_IMAGE := false
PRODUCT_BUILD_VBMETA_IMAGE := false
PRODUCT_BUILD_SUPER_EMPTY_IMAGE := false

PRODUCT_SHIPPING_API_LEVEL := $(PLATFORM_SDK_VERSION)

PRODUCT_PACKAGES += \
    vendor_compatibility_matrix.xml \
    selinux_policy_vendor \
    liblarksdroid_selinux_compat \
    android.hardware.security.keymint-service.nonsecure \
    android.hardware.health-service.example \
    android.hardware.power-service.larksdroid \
    com.android.hardware.audio.larksdroid \
    LarksDroidFrameworkDisplayOverlay \
    LarksDroidConnectivityOverlay \
    LarksDroidSettingsOverlay \
    android.hardware.ethernet.prebuilt.xml \
    android.hardware.graphics.composer3-service.larksdroid \
    larksdroid-framework-init \
    larksdroid-lmkd-compat \
    larksdroid-classpath-wrapper \
    android.hardware.graphics.allocator-service.minigbm \
    mapper.minigbm \
    libgbm_mesa \
    dri_gbm \
    radeonsi_dri \
    libgallium_dri \
    libEGL_mesa \
    libGLESv1_CM_mesa \
    libGLESv2_mesa \
    vulkan.radeon \
    vulkan.larksdroid

PRODUCT_COPY_FILES += \
    vendor/larksdroid/android/device/larksdroid_arm64/android.hardware.larksdroid_input.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.larksdroid_input.xml \
    vendor/larksdroid/android/device/larksdroid_arm64/android.software.activities_on_secondary_displays.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.software.activities_on_secondary_displays.xml \
    vendor/larksdroid/android/device/larksdroid_arm64/android.software.app_widgets.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.software.app_widgets.xml \
    frameworks/native/data/etc/android.software.freeform_window_management.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.software.freeform_window_management.xml \
    vendor/larksdroid/android/device/larksdroid_arm64/android.hardware.larksdroid_app_compatibility.xml:$(TARGET_COPY_OUT_VENDOR)/etc/permissions/android.hardware.larksdroid_app_compatibility.xml \
    vendor/larksdroid/android/device/larksdroid_arm64/audio_policy_configuration.xml:$(TARGET_COPY_OUT_VENDOR)/etc/audio_policy_configuration.xml \
    vendor/larksdroid/android/device/larksdroid_arm64/larksdroid_primary_audio_policy_configuration.xml:$(TARGET_COPY_OUT_VENDOR)/etc/larksdroid_primary_audio_policy_configuration.xml \
    frameworks/av/services/audiopolicy/config/audio_policy_volumes.xml:$(TARGET_COPY_OUT_VENDOR)/etc/audio_policy_volumes.xml \
    frameworks/av/services/audiopolicy/config/default_volume_tables.xml:$(TARGET_COPY_OUT_VENDOR)/etc/default_volume_tables.xml \
    frameworks/av/services/audiopolicy/config/surround_sound_configuration_5_0.xml:$(TARGET_COPY_OUT_VENDOR)/etc/surround_sound_configuration_5_0.xml

# HWUI reports each frame's work to a hint session, which LarksDroid's power
# service turns into utilization floors for the UI thread and RenderThread.
# Android's stream volumes start at full scale; the host mixer owns loudness.
# Codec2 clients use the AIDL software store: the cell has no hwservicemanager,
# so the default HIDL selection leaves apps with the in-process audio codecs.
# Mesa keeps compiled shaders in Android's EGL blob cache. The single-file
# cache holds 2 MB, so a game compiled every shader again at each start; the
# multi-file cache keeps up to 1 GiB per app.
# Games are not held to Android's 60 fps default: SurfaceFlinger rounds it
# down to a divisor of the host's refresh, 48 fps on a 144 Hz screen.
PRODUCT_VENDOR_PROPERTIES += \
    debug.graphics.game_default_frame_rate.disabled=true \
    ro.egl.blobcache.multifile=true \
    ro.egl.blobcache.multifile_limit=1073741824 \
    ro.egl.blobcache.multifile_entry_limit=65536 \
    debug.hwui.use_hint_manager=true \
    media.c2.hal.selection=aidl \
    persist.audio.normal_playback_period_ms=5 \
    ro.zygote=zygote64 \
    ro.vendor.larksdroid.surfaceflinger_direct=true \
    ro.vendor.larksdroid.surfaceflinger_tasks=true \
    ro.opengles.version=196610 \
    ro.hardware.egl=mesa \
    ro.hardware.vulkan=radeon \
    dalvik.vm.heapstartsize=16m \
    dalvik.vm.heapgrowthlimit=256m \
    dalvik.vm.heapsize=512m \
    dalvik.vm.heaptargetutilization=0.75 \
    dalvik.vm.heapminfree=512k \
    dalvik.vm.heapmaxfree=8m
