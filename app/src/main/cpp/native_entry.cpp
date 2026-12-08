// LSPosed native module entry; hooks only camera processes (listed in assets/native_init).
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <thread>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <link.h>
#include <fcntl.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include "native_hooks.h"
#include "capture_dump.h"

namespace {

// Same semantics as hook/common/Log.isOff: a comma/space separated skip list read
// once per process from persist.omnicam.nativeoff; "all" skips every native hook.
// The Java-side guards cannot reach these -- native hooks register when libraries
// load, before any Java feature installer runs.
bool nativeOff(const char *part) {
    static char value[PROP_VALUE_MAX] = {};
    static bool read = false;
    if (!read) {
        __system_property_get("persist.omnicam.nativeoff", value);
        for (char *p = value; *p; ++p) if (*p >= 'A' && *p <= 'Z') *p += 32;
        read = true;
    }
    if (!value[0]) return false;
    if (std::strstr(value, "all")) return true;
    char lower[64] = {};
    for (const char *s = part; *s; ++s) {
        lower[s - part] = (*s >= 'A' && *s <= 'Z') ? *s + 32 : *s;
    }
    return std::strstr(value, lower) != nullptr;
}

struct NativeApiEntries {
    uint32_t version;
    HookFunction hook;
    int (*unhook)(void *);
};

using LibraryLoadedCallback = void (*)(const char *name, void *handle);

HookFunction installHook;

int sweepLoaded(dl_phdr_info *info, size_t, void *);

void onLibraryLoaded(const char *name, void *handle) {
    if (!name) return;  // dlopen(NULL) hands back the main program
    // Diagnostic: which libraries the loader callback actually reports. The OpenCL interception
    // needs the algorithm library, and its load event is the only cue that the ICD is reachable.
    {
        static std::atomic<int> seen{0};
        int n = seen.fetch_add(1) + 1;
        if (n <= 40)
            __android_log_print(ANDROID_LOG_INFO, "NativeEntry", "loaded #%d %s", n, name);
    }
    if (!nativeOff("capturedump")) onLibraryLoadedForCaptureDump(installHook, name, handle);
    if (!nativeOff("natural")) onLibraryLoadedForNatural(name);
    if (!nativeOff("sunsetoff")) onLibraryLoadedForSunsetOff(name);
    if (!nativeOff("telesroff")) onLibraryLoadedForTeleSrOff(installHook, name, handle);
    if (!nativeOff("naturallce")) onLibraryLoadedForNaturalLce(installHook, name, handle);
    if (!nativeOff("gr")) onLibraryLoadedForGr(installHook, name, handle);
    if (!nativeOff("softlight")) onLibraryLoadedForSoftLight(installHook, name, handle);
    if (!nativeOff("filllight")) onLibraryLoadedForFillLight(installHook, name, handle);
    // LUT slots: the preview half (libCombineLut's merge) is a pure function of its arguments and is
    // installed everywhere; the capture half writes through the X9 backend's field layout, so
    // master_lut_slots.cpp keeps it X9-only.
    if (!nativeOff("lutslots")) onLibraryLoadedForLutSlots(installHook, name, handle);
    // One sweep, once the loader is live: from native_init the same walk calls into libc while the
    // module's own open/openat hooks are still being set up (SIGSEGV at pc 0), so it waits for the
    // first real load. Libraries opened before this module registered are caught by it.
    static std::atomic<bool> swept{false};
    if (!swept.exchange(true)) dl_iterate_phdr(sweepLoaded, nullptr);
}

// The photo editor renders the filter through the same libmsnativefilter: only its soft light is hooked.
void onGalleryLibraryLoaded(const char *name, void *handle) {
    if (!name) return;
    onLibraryLoadedForSoftLight(installHook, name, handle);
}

// The library is also loaded in system_server and the gallery (release license check). Patching libc
// there races threads already inside it, so the hooks are installed only in camera processes and, for the
// soft light, the gallery.
bool inProcess(const char *package) {
    char name[128] = {};
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, name, sizeof(name) - 1);
    close(fd);
    if (n <= 0) return false;
    size_t len = std::strlen(package);
    return std::strncmp(name, package, len) == 0 && (name[len] == '\0' || name[len] == ':');
}

// Libraries the camera process loads before this module registers never reach the loader callback
// (libCombineLut, for one, is opened by the SDK during startup). Walk what is mapped already and
// hand each one to the same dispatch, so a hook installed "when the library loads" also catches a
// library that is already there.
int sweepLoaded(dl_phdr_info *info, size_t, void *) {
    if (!info->dlpi_name || info->dlpi_name[0] == 0) return 0;
    // Only the libraries the module hooks: dispatching every mapped library would install unrelated hooks
    // into libraries that were already running (and crashed at pc 0 doing it).
    const bool lut = std::strstr(info->dlpi_name, "libCombineLut.so")
        || std::strstr(info->dlpi_name, "libBasicTonePhotoX9.so");
    const bool gr = std::strstr(info->dlpi_name, "libAlgoInterface.so")
        || std::strstr(info->dlpi_name, "libBasicTonePhotoX9.so")
        || std::strstr(info->dlpi_name, "libBasicTonePhoto.so");
    if (!lut && !gr) return 0;
    // A library mapped straight out of the APK can refuse RTLD_NOLOAD; a plain dlopen returns the loaded handle.
    void *handle = dlopen(info->dlpi_name, RTLD_NOLOAD | RTLD_NOW);
    if (!handle) handle = dlopen(info->dlpi_name, RTLD_NOW);
    __android_log_print(ANDROID_LOG_INFO, "NativeEntry", "swept %s handle=%p lut=%d gr=%d",
                        info->dlpi_name, handle, lut ? 1 : 0, gr ? 1 : 0);
    if (!handle) return 0;
    if (lut && !nativeOff("lutslots")) onLibraryLoadedForLutSlots(installHook, info->dlpi_name, handle);
    // The capture side: without this the preview keeps working (Java hooks) and every capture silently
    // falls back to the stock pipeline when the module registers after these libraries were mapped.
    if (gr && !nativeOff("gr")) onLibraryLoadedForGr(installHook, info->dlpi_name, handle);
    return 0;
}

}  // namespace

// Same answer as hook/common/DeviceProfile.java and the module scripts' detect_profile(): the camera's
// stock ISP tuning files are device only and cannot have been overlaid by this module, so they are
// the safe probe in the camera process, where the properties are not read here.
bool deviceIsPkj110() {
    static const bool pkj = access("/odm/lib64/camera/com.qti.tuned.zfmain.bin", F_OK) == 0
                         || access("/odm/lib64/camera/com.qti.tuned.lighthousemain.bin", F_OK) != 0;
    return pkj;
}

void hookExport(HookFunction hook, void *handle, const char *symbol, void *replacement,
                void **backup, const char *tag) {
    void *address = dlsym(handle, symbol);
    if (!address || !hook || hook(address, replacement, backup) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, tag, "native hook failed: %s", symbol);
    }
}

extern "C" __attribute__((visibility("default"), used))
LibraryLoadedCallback native_init(const NativeApiEntries *entries) {
    // The gallery editor renders its canvas through libmsnativefilter's MsRender* exports, and
    // that library is dlopened/dlclosed per editing session - inline patches repeatedly land on
    // freshly remapped code while renders are in flight, and the editor's canvas then draws
    // black (stuck too on 50MP captures). The editor-side soft light re-render is therefore
    // disabled: master photos show the stock soft light look in the editor, which matches what
    // the stock pipeline does with every other photo.
    {
        char cmd[256] = {};
        int fd = open("/proc/self/cmdline", O_RDONLY);
        if (fd >= 0) {
            ssize_t n = read(fd, cmd, sizeof(cmd) - 1);
            close(fd);
            if (n > 0) for (int i = 0; i < n; i++) if (cmd[i] == 0) cmd[i] = ' ';
        }
        __android_log_print(ANDROID_LOG_INFO, "NativeEntry", "native_init called in [%s] entries=%p", cmd, entries);
    }
    if (inProcess("com.coloros.gallery3d")) return nullptr;
    if (!inProcess("com.oplus.camera")) return nullptr;
    __android_log_print(ANDROID_LOG_INFO, "NativeEntry", "native_init in the camera process");
    installHook = entries->hook;
    // The sweep waits for the first real load because walking the loader from here crashed once, but a
    // camera that loads nothing after this module registers would then never be swept at all: sweep once
    // more from a delayed thread, where the module's own hooks are settled.
    std::thread([] {
        std::this_thread::sleep_for(std::chrono::milliseconds(400));
        dl_iterate_phdr(sweepLoaded, nullptr);
    }).detach();
    if (!nativeOff("all")) {
        if (!nativeOff("bigalloc")) installBigAllocTrace(installHook);
        if (!nativeOff("poppath")) installPopPathRemap(installHook);
        if (!nativeOff("sunsetoff")) installSunsetOff(installHook);
    }
    return onLibraryLoaded;
}
