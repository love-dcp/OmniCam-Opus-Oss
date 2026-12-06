// AI fill light, stage 1: identity probes on the portrait bokeh pre-processor.
//
// libBokehPre.so is the only GL/YUV stage the camera loads outside the closed APS encoders, so it is
// the candidate for a full-resolution radial gain. Before writing any gain, this file only proves
// which of its entries actually run during a portrait shot: each hook forwards every argument
// untouched and returns the original's value, so no pixel and no return code changes.
//
// Only C++ entries are hooked, because their parameter types are in the mangled name; the extern "C"
// bokehPreview_* wrappers have no type information and a wrong signature would corrupt the stack.
// Return types are taken as intptr_t and forwarded, which is safe for both void and value returns.
#include <android/log.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <mutex>

#include "native_hooks.h"

namespace {

constexpr char kTag[] = "FillLightProbe";
constexpr char kLibraryName[] = "libBokehPre.so";
constexpr int kLogFirst = 3;
constexpr int kLogEvery = 200;

using Yuv = intptr_t (*)(void *, unsigned char *, int, int, int, int, int, int *);
using MaskTex = intptr_t (*)(void *, int, int, bool, int *);
using LiuseTex = intptr_t (*)(void *, int, int, int, int, bool, int *);
using MaskBuffer = intptr_t (*)(void *, unsigned char *, int, int, bool, int *);
using TexCopy = intptr_t (*)(void *, int, int *, bool);

Yuv yuv;
MaskTex maskTex;
LiuseTex liuseTex;
MaskBuffer maskBuffer;
TexCopy texCopy;

std::atomic<int> yuvCalls{0}, maskTexCalls{0}, liuseCalls{0}, maskBufferCalls{0}, texCopyCalls{0};

void report(const char *label, std::atomic<int> &counter) {
    int n = counter.fetch_add(1) + 1;
    // A handful of lines at the start and then a few milestones, then silence: this sits on the
    // bokeh pre-processor's per-frame path, and an INFO line every 200 frames is a logcat write the
    // portrait preview does not need.
    if (n <= kLogFirst || n == 1000 || n == 5000 || n == 20000) {
        __android_log_print(ANDROID_LOG_INFO, kTag, "%s #%d", label, n);
    }
}

intptr_t probeYuv(void *self, unsigned char *buffer, int a, int b, int c, int d, int e, int *out) {
    report("processYUVBuffer", yuvCalls);
    return yuv ? yuv(self, buffer, a, b, c, d, e, out) : 0;
}

intptr_t probeMaskTex(void *self, int a, int b, bool c, int *out) {
    report("processTextureByMask", maskTexCalls);
    return maskTex ? maskTex(self, a, b, c, out) : 0;
}

intptr_t probeLiuse(void *self, int a, int b, int c, int d, bool e, int *out) {
    report("processTextureByMask_Liuse", liuseCalls);
    return liuseTex ? liuseTex(self, a, b, c, d, e, out) : 0;
}

intptr_t probeMaskBuffer(void *self, unsigned char *buffer, int a, int b, bool c, int *out) {
    report("processMaskBuffer", maskBufferCalls);
    return maskBuffer ? maskBuffer(self, buffer, a, b, c, out) : 0;
}

intptr_t probeTexCopy(void *self, int a, int *b, bool c) {
    report("processTextureCopy", texCopyCalls);
    return texCopy ? texCopy(self, a, b, c) : 0;
}

struct Slot {
    const char *symbol;
    void *replacement;
    void **backup;
};

void installOn(HookFunction hook, void *handle, const char *name) {
    const Slot slots[] = {
        {"_ZN10GLBokehPre16processYUVBufferEPhiiiiiPi", reinterpret_cast<void *>(probeYuv),
         reinterpret_cast<void **>(&yuv)},
        {"_ZN10GLBokehPre20processTextureByMaskEiibPi", reinterpret_cast<void *>(probeMaskTex),
         reinterpret_cast<void **>(&maskTex)},
        {"_ZN10GLBokehPre26processTextureByMask_LiuseEiiiibPi", reinterpret_cast<void *>(probeLiuse),
         reinterpret_cast<void **>(&liuseTex)},
        {"_ZN10GLBokehPre17processMaskBufferEPhiibPi", reinterpret_cast<void *>(probeMaskBuffer),
         reinterpret_cast<void **>(&maskBuffer)},
        {"_ZN10GLBokehPre18processTextureCopyEiPib", reinterpret_cast<void *>(probeTexCopy),
         reinterpret_cast<void **>(&texCopy)},
    };
    static std::mutex mutex;
    static void *hooked = nullptr;
    std::lock_guard<std::mutex> guard(mutex);
    if (hooked == handle) return;
    hooked = handle;
    int ok = 0;
    for (const Slot &slot : slots) {
        void *target = dlsym(handle, slot.symbol);
        if (!target) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "symbol missing: %s", slot.symbol);
            continue;
        }
        if (hook(target, slot.replacement, slot.backup) == 0) ok++;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "identity hooks on %s: %d/5", name, ok);
}

}  // namespace

void onLibraryLoadedForFillLight(HookFunction hook, const char *name, void *handle) {
    static bool lookedForPreloaded = false;
    if (name && std::strstr(name, kLibraryName)) {
        installOn(hook, handle, name);
        return;
    }
    // The library may already be mapped before this module sees a load callback.
    if (!lookedForPreloaded) {
        lookedForPreloaded = true;
        if (void *preloaded = dlopen(kLibraryName, RTLD_NOW | RTLD_NOLOAD)) {
            installOn(hook, preloaded, kLibraryName);
        }
    }
}
