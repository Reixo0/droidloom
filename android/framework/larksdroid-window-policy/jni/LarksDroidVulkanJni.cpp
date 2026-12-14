// Copyright 2026 Droidloom. SPDX-License-Identifier: GPL-3.0-or-later
#include "LarksDroidVulkan.h"

#include <dlfcn.h>
#include <jni.h>

extern "C" __attribute__((used, visibility("default")))
const char LARKSDROID_VULKAN_CAPABILITIES_ABI[] = "LARKSDROID_VULKAN_CAPABILITIES_ABI=2;";

extern "C" JNIEXPORT jintArray JNICALL
Java_com_android_server_LarksDroidGraphicsCapabilities_probeVulkan(JNIEnv* env, jclass) {
    void* loader = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!loader) return nullptr;
    auto getProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(
            dlsym(loader, "vkGetInstanceProcAddr"));
    const auto capabilities = larksdroid::detectVulkan(getProc);
    dlclose(loader);
    if (!capabilities.version && !capabilities.hwui) return nullptr;
    const jint values[] = {static_cast<jint>(capabilities.version), capabilities.level,
            capabilities.hwui ? 1 : 0};
    jintArray result = env->NewIntArray(3);
    if (result) env->SetIntArrayRegion(result, 0, 3, values);
    return result;
}
