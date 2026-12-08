// GR port, native half.
//
// The GR mode reuses the professional (master) capture pipeline. GR frames are recognised by the
// gr_effect_size APS setting (63) and get:
//   * BasicTone: the GR LMT/SC/CWCM tree (staged by service.sh) instead of the host ODM tree;
//   * no artistic vignette from the V1 vignette parameters;
//   * the Meishe V1 filter node (clarity, vignette, grain), run with the GR capture mode.
// Master frames (capture mode 33) get the live master-colour LMT instead (master_color.cpp), unless
// files/jiege/mastercolor/off exists.
// Offsets are for the engine libraries of ROM 17.0.1.200 (libAlgoInterface.so).
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <cinttypes>
#include <cmath>
#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <mutex>
#include <vector>
#include <string>
#include <sys/system_properties.h>
#include <unistd.h>
#include <unordered_map>

#include "native_hooks.h"

namespace {

constexpr char kTag[] = "RicohGrPort";
constexpr char kGrLmtPath[] = "/data/user/0/com.oplus.camera/files/ricoh_gr/lmt";
constexpr char kHostLmtPath[] = "/odm/etc/camera/basictone/lmt";
constexpr uint32_t kGrCaptureMode = 37;
constexpr uint32_t kMasterCaptureMode = 33;

// APS setting keys use libc++'s 24-byte short-string layout on this firmware.
struct alignas(8) SettingKey {
    uint8_t length;
    char text[23];
};
const SettingKey kGrSizeKey = {28, "gr_effect_size"};

// `android::getSettingInt` is not exported, so it is reached by address - the ONE raw value in this
// file that changes between builds. Each layout carries the first four instructions of the function
// so a build picks its own entry, and so a wrong entry fails safe: nothing is called and the camera
// keeps its own tone path instead of jumping into the middle of an unrelated function.
//
//   PMA110 camera 7.006.103   (this module's baseline, 17.0.1.200)
//   PMA110 camera 7.006.77
//   PKJ110 ColorOS 17 F.21 / camera 7.006.94
//   PKJ110 camera 7.006.317   (accessor relocated into the AlgoInterface body)
//
// The X9 Ultra 7.006.103 and the X8 Ultra 7.006.317 builds share the same prologue, so the offset is
// part of the entry: matching is "these bytes at this offset", never a signature scan.
struct SettingIntLayout {
    const char *build;
    uint8_t prologue[16];
    uintptr_t offset;
};

constexpr SettingIntLayout kSettingIntLayouts[] = {
    {// Find X9 Ultra (PMA110), camera 7.006.103
     "PMA110/7.006.103",
     {0x3f, 0x23, 0x03, 0xd5, 0xff, 0x03, 0x02, 0xd1,
      0xfd, 0x7b, 0x05, 0xa9, 0xf5, 0x33, 0x00, 0xf9},
     0x15389cc},
    {// Find X9 Ultra (PMA110), camera 7.006.77
     "PMA110/7.006.77",
     {0x3f, 0x23, 0x03, 0xd5, 0xff, 0x43, 0x02, 0xd1,
      0xfd, 0x7b, 0x06, 0xa9, 0xf5, 0x3b, 0x00, 0xf9},
     0x150cdd0},
    {// Find X8 Ultra (PKJ110), ColorOS 17 F.21 / camera 7.006.94
     "PKJ110/7.006.94",
     {0x3f, 0x23, 0x03, 0xd5, 0xff, 0x43, 0x02, 0xd1,
      0xfd, 0x7b, 0x06, 0xa9, 0xf6, 0x57, 0x07, 0xa9},
     0x13f46d4},
    {// Find X8 Ultra (PKJ110), camera 7.006.317
     "PKJ110/7.006.317",
     {0x3f, 0x23, 0x03, 0xd5, 0xff, 0x03, 0x02, 0xd1,
      0xfd, 0x7b, 0x05, 0xa9, 0xf5, 0x33, 0x00, 0xf9},
     0x1420188},
};

int (*getSettingInt)(void *settings, const void *key, int fallback);
void (*originalGetLmtParams)(void *, void *, int);
void (*originalGetVigParams)(void *, void *, void *);
int (*originalFilterProcessV2)(void *, int);
int (*filterProcessV1)(void *, int);
int (*filterRegisterV1)(void *, int);
int (*filterUnregisterV1)(void *, int);
uintptr_t (*originalProcessCore)(void *, void *, void *, void *, void *);
uintptr_t (*originalLoadLut)(void *, int);
uintptr_t (*originalLoadLut3)(void *, int, const char *, bool);

// getLmtParamsV1 runs per frame before BasicTone; remember which LUT tree belongs to each parameter
// block so processCore/loadLut (which no longer see the frame) can pick it.
enum Profile { kUnknown = -1, kHost = 0, kGr = 1, kMaster = 2 };
struct FrameProfile {
    Profile profile = kHost;
    bool master = false;  // a master capture, whatever LUT tree it uses
    MasterColorCapture capture;
};
std::mutex profileMutex;
std::unordered_map<void *, FrameProfile> frameProfiles;
thread_local int activeProfile = kUnknown;
thread_local bool activeMaster = false;
thread_local std::string activeMasterDir;

bool isGrFrame(void *frame) {
    // No accessor resolved for this build: report "not a GR frame" so the stock tone path stays.
    if (!getSettingInt) return false;
    void *settings = *reinterpret_cast<void **>(static_cast<char *>(frame) + 0x8110);
    return getSettingInt(settings, &kGrSizeKey, 0) == 63;
}

void getLmtParams(void *parameters, void *frame, int stage) {
    bool gr = isGrFrame(frame);
    originalGetLmtParams(parameters, frame, stage);
    FrameProfile profile;
    profile.profile = gr ? kGr : kHost;
    uint32_t mode = *reinterpret_cast<uint32_t *>(static_cast<char *>(frame) + 0x18);
    profile.master = !gr && mode == kMasterCaptureMode;
    if (!gr && mode == kMasterCaptureMode && monoPanSelected()) {
        // The M3 vignette table is keyed by the frame's scene lux index.
        MasterColorCapture info;
        if (masterColorCaptureInfo(frame, *reinterpret_cast<int32_t *>(static_cast<char *>(parameters) + 0x3c), info) && info.luxIndex >= 0)
            monoPanSetFrameLux(info.luxIndex);
    }
    std::string look;
    float toneWeight = 1, colourWeight = 1;
    mastercolor::Params params;
    if (!gr && mode == kMasterCaptureMode && masterColorLook(look, toneWeight, colourWeight, params)) {
        // ProcessParam +0x3c is the frame CCT filled by getLmtParamsV1.
        int cct = *reinterpret_cast<int32_t *>(static_cast<char *>(parameters) + 0x3c);
        if (masterColorCaptureInfo(frame, cct, profile.capture)) {
            profile.capture.look = look;
            profile.capture.toneWeight = toneWeight;
            profile.capture.colourWeight = colourWeight;
            profile.capture.params = params;
            profile.profile = kMaster;
        }
    }
    {
        static std::chrono::steady_clock::time_point lastLog{};
        const auto now = std::chrono::steady_clock::now();
        if (now - lastLog > std::chrono::seconds(2)) {
            lastLog = now;
            __android_log_print(ANDROID_LOG_INFO, "MasterCapture",
                                "getLmtParams mode=%u gr=%d profile=%d master=%d look=%s",
                                mode, gr ? 1 : 0, int(profile.profile), profile.master ? 1 : 0,
                                profile.capture.look.c_str());
        }
    }
    std::lock_guard<std::mutex> lock(profileMutex);
    // Bounded: processCore erases its own entry, so anything still here belongs to a frame whose
    // processCore never ran. If the engine ever hands out a fresh ProcessParam per frame instead of
    // reusing addresses, the map would otherwise grow without limit for the life of the process.
    // A handful of frames are in flight at once, so dropping the backlog cannot lose a live one.
    if (frameProfiles.size() >= 512) {
        static std::atomic<bool> warned{false};
        frameProfiles.clear();
        if (!warned.exchange(true))
            __android_log_print(ANDROID_LOG_INFO, kTag, "profile map trimmed at 512 entries");
    }
    frameProfiles[parameters] = profile;
}

void getVigParams(void *parameters, void *frame, void *planes) {
    originalGetVigParams(parameters, frame, planes);
    uint32_t mode = *reinterpret_cast<uint32_t *>(static_cast<char *>(frame) + 0x18);
    bool monoPan = mode == kMasterCaptureMode && monoPanSelected();
    auto *enabled = static_cast<uint8_t *>(parameters) + 0x1a;
    if (mode == kMasterCaptureMode && !isGrFrame(frame) && !monoPan) {
        if (masterColorOpticalVignette()) {
            const bool nativeOn = *enabled != 0;
            masterColorSetNativeVignette(nativeOn);
            if (nativeOn) *enabled = 0;
        }
    }
    // MonoPan50 draws the M3 vignette itself (monopan_grain.cpp): the master switch decides whether, the stock one stays off.
    if (monoPan) monoPanSetVignette(*enabled != 0);
    if (isGrFrame(frame) || monoPan) *enabled = 0;
}

int withGrCaptureMode(int (*operation)(void *, int), void *frame, int stage) {
    auto *mode = reinterpret_cast<uint32_t *>(static_cast<char *>(frame) + 0x18);
    uint32_t previous = *mode;
    *mode = kGrCaptureMode;
    int result = operation(frame, stage);
    *mode = previous;
    return result;
}

int filterProcessV2(void *frame, int stage) {
    if (!isGrFrame(frame)) return originalFilterProcessV2(frame, stage);
    // Registration happens before gr_effect_size is attached, so the V1 node's whole lifecycle
    // is scoped to this call, where the frame is known to be GR. The per-image object is
    // consumed after capture; session and request modes are untouched.
    int registration = withGrCaptureMode(filterRegisterV1, frame, stage);
    if (registration != 0) return registration;
    int result = withGrCaptureMode(filterProcessV1, frame, stage);
    withGrCaptureMode(filterUnregisterV1, frame, stage);
    return result;
}

// Closed route, kept for the record: processCore's Image carries the planes as a GPU address (measured
// 0xc0000001000, which appears in no line of /proc/self/maps -- the process' address space stops near 0x768c...),
// so the finished capture cannot be rewritten from the CPU here. The guard below is what proved it: it refused the
// write and logged "planes not writable" instead of faulting. Keep the switch off (default); the capture's GR
// saturation stays in the composed LUT, and making that hue-neutral needs the pre-compensation described in
// docs/X8U.md rather than a pixel pass.
static bool captureStageWanted() {
    static int cached = -1;
    if (cached < 0) {
        char value[PROP_VALUE_MAX] = {};
        __system_property_get("persist.omnicam.grpx", value);
        cached = value[0] == '1' ? 1 : 0;
    }
    return cached == 1;
}

// True when [address, address+size) is inside a writable mapping of this process.
static bool rangeWritable(const void *address, size_t size) {
    const uintptr_t from = reinterpret_cast<uintptr_t>(address), to = from + size;
    FILE *maps = std::fopen("/proc/self/maps", "re");
    if (!maps) return false;
    char line[512];
    bool ok = false;
    while (!ok && std::fgets(line, sizeof(line), maps)) {
        uintptr_t lo = 0, hi = 0;
        char perms[8] = {};
        if (std::sscanf(line, "%" SCNxPTR "-%" SCNxPTR " %7s", &lo, &hi, perms) != 3) continue;
        if (perms[0] != 'r' || perms[1] != 'w') continue;
        ok = from >= lo && to <= hi;
    }
    std::fclose(maps);
    return ok;
}

// The GR saturation on the finished capture: planar 8-bit RGB, three planes of width*height.
static void applyCaptureSaturation(void *image) {
    if (!image || !captureStageWanted()) return;
    const int row = grSaturationRow();
    if (row == 0) return;
    const int *header = static_cast<const int *>(image);
    const int width = header[0], height = header[1];
    // Capture only: the same hook sees the preview's 1280x960 and the capture's 4096x3072.
    if (width < 3000 || height < 2000) return;
    const size_t plane = size_t(width) * size_t(height);
    if (header[3] != int(plane) || header[4] != int(plane * 3)) return;
    auto *const *pointers = static_cast<void *const *>(image);
    unsigned char *r = static_cast<unsigned char *>(pointers[0]);
    if (!r || !rangeWritable(r, plane * 3)) {
        __android_log_print(ANDROID_LOG_ERROR, "GrCaptureStage",
                            "skipped: %dx%d planes not writable at %p", width, height, static_cast<void *>(r));
        return;
    }
    unsigned char *g = r + plane, *b = r + 2 * plane;
    const float amount = float(std::max(-40, std::min(40, row))) / 40.0f;
    const float gain = 1.0f + 0.9f * amount;
    for (size_t i = 0; i < plane; ++i) {
        const float rf = r[i] * (1.0f / 255.0f), gf = g[i] * (1.0f / 255.0f), bf = b[i] * (1.0f / 255.0f);
        const float luma = 0.2627f * rf + 0.6780f * gf + 0.0593f * bf;
        float scale = 1.0f;
        for (float channel : {rf, gf, bf}) {
            const float step = (channel - luma) * gain;
            if (step > 1e-6f) scale = std::min(scale, std::max(0.0f, (1.0f - luma) / step));
            else if (step < -1e-6f) scale = std::min(scale, std::max(0.0f, luma / -step));
        }
        auto put = [&](unsigned char *planeData, float channel) {
            const float out = luma + (channel - luma) * gain * scale;
            planeData[i] = static_cast<unsigned char>(std::lround(std::max(0.0f, std::min(1.0f, out)) * 255.0f));
        };
        put(r, rf);
        put(g, gf);
        put(b, bf);
    }
    static bool logged = false;
    if (!logged) {
        logged = true;
        __android_log_print(ANDROID_LOG_INFO, "GrCaptureStage", "GR capture saturation row %d on %dx%d", row, width, height);
    }
}

// Discovery: log the Image structs BasicTone passes to processCore (no writes). See dumpImages().
static bool imageDumpWanted() {
    static int cached = -1;
    if (cached < 0) {
        char value[PROP_VALUE_MAX] = {};
        __system_property_get("persist.omnicam.grimgdump", value);
        cached = value[0] == '1' ? 1 : 0;
    }
    return cached == 1;
}

static void dumpImages(const char *when, void *input, void *output) {
    static std::mutex dumpMutex;
    static std::vector<int> seen;   // widths already reported, one line per distinct size
    std::lock_guard<std::mutex> lock(dumpMutex);
    for (int k = 0; k < 2; k++) {
        void *image = k == 0 ? input : output;
        if (!image) continue;
        const int *i = static_cast<const int *>(image);
        const void *const *p = static_cast<const void *const *>(image);
        bool known = false;
        for (int width : seen) known = known || width == i[0];
        if (known) continue;
        seen.push_back(i[0]);
        __android_log_print(ANDROID_LOG_INFO, "GrImage", "%s %s ints %d %d %d %d %d %d | ptrs %p %p %p %p",
                            when, k == 0 ? "in " : "out", i[0], i[1], i[2], i[3], i[4], i[5],
                            p[0], p[1], p[2], p[3]);
    }
}

uintptr_t processCore(void *object, void *input, void *output, void *parameters, void *metadata) {
    int previous = activeProfile;
    bool previousMaster = activeMaster;
    std::string previousDir = activeMasterDir;
    activeProfile = kUnknown;
    activeMaster = false;
    FrameProfile profile;
    bool known = false;
    {
        std::lock_guard<std::mutex> lock(profileMutex);
        auto found = frameProfiles.find(parameters);
        if (found != frameProfiles.end()) {
            profile = found->second;
            known = true;
            frameProfiles.erase(found);
        }
    }
    if (known && profile.profile == kGr && imageDumpWanted()) dumpImages("before", input, output);
    if (known) {
        activeProfile = profile.profile;
        activeMaster = profile.master;
        if (profile.profile == kMaster) {
            // BasicTone_OGL::processCore logs Image +0 / +4 as the width and height.
            int width = *static_cast<int32_t *>(input), height = static_cast<int32_t *>(input)[1];
            activeMasterDir = masterColorCaptureDir(profile.capture, width, height);
            if (activeMasterDir.empty()) activeProfile = kHost;
        }
    }
    uintptr_t result = originalProcessCore(object, input, output, parameters, metadata);
    if (known && profile.profile == kGr) {
        applyCaptureSaturation(input);
        if (imageDumpWanted()) dumpImages("after ", input, output);
    }
    activeProfile = previous;
    activeMaster = previousMaster;
    activeMasterDir = previousDir;
    return result;
}

// Is the X10 palette backend the one loaded? post-fs-data.sh / post-mount.sh set this property on
// PKJ110, where the stock library has no palette at all (see module/post-mount.sh). It is absent on
// PMA110, so the X9U profile keeps its own behaviour.
bool paletteBackendActive() {
    static int cached = -1;
    if (cached < 0) {
        char value[PROP_VALUE_MAX] = {0};
        cached = (__system_property_get("persist.omnicam.palettebt", value) > 0 && value[0] == '1') ? 1 : 0;
    }
    return cached == 1;
}

// The X10 backend opens LMTPhotoLut0..3 in the directory the LMT swap points at, while the baker
// writes LMTLut0..5. master_color.cpp remaps those names as well; publishing a hard link here
// (same inode, no extra space) keeps the loader working even when the path hook is not in the
// chain, which is the difference between a graded capture and a fault inside readLMTLut.
void publishX10LmtNames(const std::string &dir) {
    if (dir.empty()) return;
    for (int i = 0; i < 4; ++i) {
        std::string from = dir + "/LMTLut" + std::to_string(i);
        std::string to = dir + "/LMTPhotoLut" + std::to_string(i);
        if (::access(to.c_str(), F_OK) == 0) continue;
        if (::access(from.c_str(), R_OK) != 0) continue;
        ::link(from.c_str(), to.c_str());
    }
}

// Points the object's LMT directory at the tree of the profile this frame belongs to. +0x008 is a
// 256-byte path buffer and +0xeb0 a cache key the vendor never compares against the path, so the key
// is invalidated to force a reload. Both offsets are the same on the X9 and X8 builds (same class).
// The BasicTone object layout of the backend that was hooked. The path buffer (+0x008) is the same
// on both builds; the cache key is not (X9 +0xeb0, X10 +0x10b8, which on the X10 build is next to
// the SC node count at +0xeb0 -- writing -1 there would size an allocation of ~16 GB).
const BasicToneLayout *backendLayout;

void applyProfilePath(void *object) {
    if (activeProfile == kUnknown) return;
    // The X10 palette backend opens LMTPhotoLut0..3 in whatever tree the frame hands over --
    // the master-colour tree and the GR tree alike. Both bake their tables as LMTLutN, so the
    // backend's request lands on nothing and readLMTLut dereferences a null path (SIGSEGV on
    // the GR still thread). Publish the four hard links in each tree before pointing at it.
    if ((activeProfile == kMaster || activeProfile == kGr) && paletteBackendActive()) {
        static std::string published;
        const char *tree = activeProfile == kGr ? kGrLmtPath : activeMasterDir.c_str();
        if (tree[0] != 0 && published != tree) {
            publishX10LmtNames(tree);
            published = tree;
        }
    }
    char *lmtPath = static_cast<char *>(object) + 0x008;
    const char *desired = activeProfile == kGr ? kGrLmtPath
                        : activeProfile == kMaster ? activeMasterDir.c_str() : kHostLmtPath;
    if (std::strlen(desired) < 240 && std::strcmp(lmtPath, desired) != 0) {
        std::strcpy(lmtPath, desired);
        if (backendLayout) *reinterpret_cast<int *>(static_cast<char *>(object) + backendLayout->cacheKey) = -1;
        __android_log_print(ANDROID_LOG_INFO, kTag, "BasicTone profile=%s path=%s",
                            activeProfile == kGr ? "GR" : activeProfile == kMaster ? "master-colour" : "host", desired);
    }
}

// The loader the 7.006.103 build exports: loadLut(CamMode).
uintptr_t loadLut(void *object, int mode) {
    if (!originalLoadLut) return 0;
    applyProfilePath(object);
    return originalLoadLut(object, mode);
}

// The loader the X8 Ultra build exports: loadLut(CamMode, const char *settingPath, bool). The setting
// path is only echoed by the caller's own ini lookups, so it is passed through untouched -- rewriting
// it would break the TriggerBIN lookups that hang off it.
uintptr_t loadLut3(void *object, int mode, const char *settingPath, bool flag) {
    if (!originalLoadLut3) return 0;
    applyProfilePath(object);
    return originalLoadLut3(object, mode, settingPath, flag);
}

// Picks the setting accessor of this build out of kSettingIntLayouts. Returns null when no entry
// matches, which is the safe answer: isGrFrame() then reports "not GR" and the camera keeps its own
// tone path (a GR capture graded with the host LMT) instead of calling into an unknown function.
//
// The bytes are only compared when the address is inside one of the object's mapped segments: a
// table entry for another build can point into a gap between segments, and reading there would
// fault instead of failing safe.
struct SegmentProbe {
    uintptr_t base;
    uintptr_t offset;
    size_t length;
    bool inside;
};

int probeSegment(dl_phdr_info *info, size_t, void *data) {
    auto *probe = static_cast<SegmentProbe *>(data);
    if (info->dlpi_addr != probe->base) return 0;
    uintptr_t address = probe->base + probe->offset;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const auto &header = info->dlpi_phdr[i];
        if (header.p_type != PT_LOAD) continue;
        uintptr_t start = info->dlpi_addr + header.p_vaddr;
        uintptr_t end = start + header.p_filesz;
        if (address >= start && address + probe->length <= end) {
            probe->inside = true;
            return 1;
        }
    }
    return 0;
}

bool readableAt(uintptr_t base, uintptr_t offset, size_t length) {
    SegmentProbe probe{base, offset, length, false};
    dl_iterate_phdr(probeSegment, &probe);
    return probe.inside;
}

void *resolveSettingInt(void *base) {
    for (const auto &layout : kSettingIntLayouts) {
        if (!readableAt(reinterpret_cast<uintptr_t>(base), layout.offset, sizeof(layout.prologue))) {
            continue;
        }
        auto *candidate = static_cast<char *>(base) + layout.offset;
        if (std::memcmp(candidate, layout.prologue, sizeof(layout.prologue)) == 0) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "getSettingInt layout=%s offset=%#lx",
                                layout.build, static_cast<unsigned long>(layout.offset));
            return candidate;
        }
    }
    __android_log_print(ANDROID_LOG_ERROR, kTag,
                        "getSettingInt: no known layout matched, GR frame detection disabled");
    return nullptr;
}

void hookAlgoInterface(HookFunction hook, void *handle) {
    if (!gAlgoInterfaceHandle) gAlgoInterfaceHandle = handle;
    if (originalGetLmtParams) return;
    const char *lmtSymbol = "_ZN7android14getLmtParamsV1ER12ProcessParamPNS_15AlgoProcessDataEi";
    Dl_info info{};
    void *lmtAddress = dlsym(handle, lmtSymbol);
    if (!lmtAddress || !dladdr(lmtAddress, &info)) return;
    // The setting accessor getLmtParamsV1 calls (0x1fd438c in the 7.006.103 build), by fingerprint:
    // an unknown build leaves it null and only GR frame detection is lost.
    getSettingInt = reinterpret_cast<decltype(getSettingInt)>(resolveSettingInt(info.dli_fbase));
    hookExport(hook, handle, lmtSymbol, reinterpret_cast<void *>(getLmtParams),
               reinterpret_cast<void **>(&originalGetLmtParams), kTag);
    filterProcessV1 = reinterpret_cast<decltype(filterProcessV1)>(
        dlsym(handle, "_ZN7android15doFilterProcessEPNS_15AlgoProcessDataEi"));
    filterRegisterV1 = reinterpret_cast<decltype(filterRegisterV1)>(
        dlsym(handle, "_ZN7android16doFilterRegisterEPNS_15AlgoProcessDataEi"));
    filterUnregisterV1 = reinterpret_cast<decltype(filterUnregisterV1)>(
        dlsym(handle, "_ZN7android18doFilterUnregisterEPNS_15AlgoProcessDataEi"));
    hookExport(hook, handle, "_ZN7android17doFilterProcessV2EPNS_15AlgoProcessDataEi",
               reinterpret_cast<void *>(filterProcessV2),
               reinterpret_cast<void **>(&originalFilterProcessV2), kTag);
    hookExport(hook, handle,
               "_ZN7android14getVigParamsV1ER12ProcessParamPNS_15AlgoProcessDataERK15ApsBufferPlanes",
               reinterpret_cast<void *>(getVigParams),
               reinterpret_cast<void **>(&originalGetVigParams), kTag);
}

void hookBasicTone(HookFunction hook, const char *name, void *handle) {
    if (originalProcessCore && (originalLoadLut || originalLoadLut3)) return;
    // The X10 router exports getAlgoAPI only; its X9 backend keeps these BasicTone_OGL entries.
    const char *coreSymbol = "_ZN13BasicTone_OGL11processCoreEP5ImageS1_PvS2_";
    if (!dlsym(handle, coreSymbol)) return;
    // Same class on both builds, 0x208 bytes wider on the X10 palette one; only the loader's cache
    // key is read from it here.
    backendLayout = basicToneLayout(name);
    if (!backendLayout) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "unknown BasicTone backend %s, LMT tree swap disabled", name);
        return;
    }
    hookExport(hook, handle, coreSymbol, reinterpret_cast<void *>(processCore),
               reinterpret_cast<void **>(&originalProcessCore), kTag);
    // Two loaders exist across builds: loadLut(CamMode) on the 7.006.103 engine, loadLut(CamMode,
    // const char*, bool) on the X8 Ultra one. Hook whichever this library exports; a build with
    // neither keeps its own tree.
    static const char kLoadLut[] = "_ZN13BasicTone_OGL7loadLutE7CamMode";
    static const char kLoadLut3[] = "_ZN13BasicTone_OGL7loadLutE7CamModePKcb";
    if (dlsym(handle, kLoadLut)) {
        hookExport(hook, handle, kLoadLut, reinterpret_cast<void *>(loadLut),
                   reinterpret_cast<void **>(&originalLoadLut), kTag);
    } else if (dlsym(handle, kLoadLut3)) {
        hookExport(hook, handle, kLoadLut3, reinterpret_cast<void *>(loadLut3),
                   reinterpret_cast<void **>(&originalLoadLut3), kTag);
        __android_log_print(ANDROID_LOG_INFO, kTag, "loadLut3 loader (this build has no loadLut(CamMode))");
    } else {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "no LMT loader found, LMT tree swap disabled");
    }
}

}  // namespace

bool basicToneMasterFrame() {
    return activeMaster;
}

// True while BasicTone processes a GR capture: the same professional pipeline, GR LMT tree. The
// module's LUT slots use it to tell a GR frame (their saturation stage only) from a master one.
bool basicToneGrFrame() {
    return activeProfile == kGr;
}

void onLibraryLoadedForGr(HookFunction hook, const char *name, void *handle) {
    if (std::strstr(name, "libAlgoInterface.so")) {
        hookAlgoInterface(hook, handle);
    } else if (std::strstr(name, "libBasicTonePhotoX9.so") || std::strstr(name, "libBasicTonePhoto.so")) {
        hookBasicTone(hook, name, handle);
    }
}
