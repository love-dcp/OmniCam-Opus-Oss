// Master LUT slots: two tables of the module's own, composed into the stock master BasicTone chain.
//
// The stock chain (libBasicTonePhoto, libCombineLut) merges, per frame, the style LMT, the SC table
// (影调 Cont / 饱和度 Sat) and the CWCM table (冷暖 CoWa / 青品 CyMa) into one table:
// CWCM(SC(LMT(x))). Capture then applies ODT (when on) and the vignette; preview applies nothing more.
// The slots make it Post(CWCM(SC(Pre(LMT(x))))):
//   * Pre, before every stock adjustment: shaping (对比度, later 高光 / 暗部亮度).
//   * Post, after them: colouring on the final colours (彩色 Fx 蓝, later 分离色调, 片基).
// A middle slot (between SC and CWCM) is not built: it would be the CWCM fuse's output, as Pre is
// for SC.
//
// Each slot is an ordered list of stages, each a function of HLG-coded P3 RGB in 0..1 that is the
// identity at its zero parameter. Stages run on the stock table's own entries, so there is no
// resampling beyond the stock merges.
//
// Capture (libBasicTonePhotoX9.so, BasicTone_OGL::loadContext): the merges go through
// BasicTone::MergeLutTet_resize(src, lut, dst, nSrc, nLut), planar tables, channel 0 fastest.
//   resize(LMT, SC∘CWCM, dst)   stock adjustments set        -> src Pre(LMT), dst Post(dst)
//   resize(LMT, ODT, dst)       stock adjustments all zero  -> src Post(Pre(LMT))
//   resize(dst, ODT, dst)       the ODT pass                -> untouched
//   load3DLut(LMT)              all zero, ODT off           -> src Post(Pre(LMT))
// The LMT buffer is cached across frames, so the slots work on copies.
// Preview (libCombineLut.so, Param_BasicTone_CPU::BasicToneProcessNext): MergeLutTet_resize2rgb(LMT,
// SC∘CWCM, dst, nSrc, nLut, begin, end), four threads over [begin, end), dst interleaved RGB. With
// every stock adjustment at zero the stock copies the LMT without a call; the Java half then applies
// Post(Pre()) to the returned table (MasterLutSlots.java).
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <functional>
#include <initializer_list>
#include <memory>
#include <mutex>
#include <string>
#include <sys/system_properties.h>
#include <vector>

#include "master_fx_blue.h"
#include "monopan_tone.h"
#include "soft_light_curve.h"
#include "native_hooks.h"

namespace {

constexpr char kTag[] = "MasterLutSlots";
constexpr char kRicohLmt[] = "/data/user/0/com.oplus.camera/files/ricoh_gr/lmt";

// BasicTone table pointers. Two backends ship the same class with the same member order, 0x208 bytes
// apart: the X9 engine (libBasicTonePhotoX9.so) and the X10 palette build (libBasicTonePhoto.so,
// the Find X8 Ultra's). The X10 offsets were read off that library's own Malloc/freeLutCPU pair
// (LMTLutMalloc stores +0xf50, SCLutMalloc +0xf60, CWCMLutMalloc +0xf68, ODTLutMalloc +0xf58,
// DitherMalloc +0xf48, freeLutCPU clears the same five) and confirmed at the merge call site in
// BasicTone_OGL::loadContext, which loads src from +0xf50 and lut from +0xf60.
constexpr BasicToneLayout kX9Layout = {0xd48, 0xd50, 0xd58, 0xeb0};
constexpr BasicToneLayout kX10Layout = {0xf50, 0xf58, 0xf60, 0x10b8};

// The layout of the backend that was hooked. Null until one installs, which keeps every field access
// behind the same "is this the LMT table" test the X9 build always had.
std::atomic<const BasicToneLayout *> activeLayout{nullptr};

// Slot parameters, in MasterLutSlots.Param order.
enum Param { kContrast, kFxBlue, kMonoPan, kGrSaturation, kParamCount };

// The GR bar's saturation row, in its own units: Lut3dDataManager.A stores what BaseMode.x2 was
// handed, and the bar steps -4..+4 at 10 per step, so -40..+40 is full travel.
constexpr float kGrSatFull = 40.0f;

/** A cube of n³ RGB entries, planar, channel 0 fastest, as the stock tables. */
struct Cube {
    int n = 0;
    std::vector<float> v;

    // Tetrahedral interpolation, as BasicTone::MergeLutTet.
    void lookup(const float in[3], float out[3]) const {
        const int last = n - 1, plane = n * n * n;
        float f[3];
        int i0[3], i1[3];
        for (int c = 0; c < 3; ++c) {
            float x = std::clamp(in[c], 0.0f, 1.0f) * last;
            i0[c] = std::min(static_cast<int>(x), last);
            i1[c] = std::min(i0[c] + 1, last);
            f[c] = x - i0[c];
        }
        auto at = [&](int r, int g, int b, int c) { return v[c * plane + b * n * n + g * n + r]; };
        // Order the fractions; walk the cube's diagonal through the matching tetrahedron.
        int order[3] = {0, 1, 2};
        std::sort(order, order + 3, [&](int a, int b) { return f[a] > f[b]; });
        int idx[3] = {i0[0], i0[1], i0[2]};
        float weight = 1.0f - f[order[0]];
        for (int c = 0; c < 3; ++c) out[c] = weight * at(idx[0], idx[1], idx[2], c);
        for (int k = 0; k < 3; ++k) {
            idx[order[k]] = i1[order[k]];
            float w = f[order[k]] - (k < 2 ? f[order[k + 1]] : 0.0f);
            for (int c = 0; c < 3; ++c) out[c] += w * at(idx[0], idx[1], idx[2], c);
        }
    }
};

using Stage = std::function<void(float rgb[3])>;

// The same luma-preserving matrix the master slots' colour stages use, driven by the GR saturation
// row: the GR tone tree's own Sat ladder selects among the SC tables, and the engine reads an SC
// table as a luminance curve alone (the three channel planes are 1-D, and the three tables on the
// Sat axis have to change the luminance to do anything at all -- docs/MODULE.md). So the row is made
// real here, on the composed colours, after CWCM.
bool grSaturationStage(int value, Stage &stage) {
    if (value == 0) return false;
    float amount = std::clamp(value / kGrSatFull, -1.0f, 1.0f);
    float gain = 1.0f + 0.9f * amount;  // -1 -> 0.1 (nearly grey), +1 -> 1.9
    stage = [gain](float rgb[3]) {
        // Rec.2020 luma of the HLG-coded frame: any positive weights keep a neutral neutral.
        const float luma = 0.2627f * rgb[0] + 0.6780f * rgb[1] + 0.0593f * rgb[2];
        // The delta is attenuated as a whole when a channel would leave [0, 1]: clamping each channel on its own
        // stops one at the rail while the others keep moving, which shifts hue (measured: +40 read as a warm cast).
        float scale = 1.0f;
        for (int c = 0; c < 3; ++c) {
            const float step = (rgb[c] - luma) * gain;
            if (step > 1e-6f) scale = std::min(scale, std::max(0.0f, (1.0f - luma) / step));
            else if (step < -1e-6f) scale = std::min(scale, std::max(0.0f, luma / -step));
        }
        for (int c = 0; c < 3; ++c)
            rgb[c] = std::clamp(luma + (rgb[c] - luma) * gain * scale, 0.0f, 1.0f);
    };
    return true;
}

struct Slots {
    std::vector<Stage> pre, post;  // master chain around the stock adjustments
    std::vector<Stage> grPost;     // GR saturation, on the composed colours
};

std::mutex slotsMutex;
std::shared_ptr<const Slots> current = std::make_shared<Slots>();

std::shared_ptr<const Slots> slots() {
    std::lock_guard<std::mutex> lock(slotsMutex);
    return current;
}

bool readCube(const std::string &path, int n, Cube &cube) {
    cube.n = n;
    cube.v.assign(3 * n * n * n, 0.0f);
    FILE *file = std::fopen(path.c_str(), "re");
    if (!file) return false;
    size_t read = std::fread(cube.v.data(), sizeof(float), cube.v.size(), file);
    std::fclose(file);
    return read == cube.v.size();
}

// 对比度: the Ricoh GR contrast, the Cont axis of the GR SC tables at Sat 0 (Lut3 / Lut4 / Lut5 for
// -100 / 0 / 100), blended between nodes as BasicTone::fuseUtilLut does.
bool contrastStage(int value, Stage &stage) {
    static std::mutex cacheMutex;
    static Cube low, zero, high;
    static bool loaded = false;
    {
        std::lock_guard<std::mutex> lock(cacheMutex);
        if (!loaded) {
            std::string root = kRicohLmt;
            loaded = readCube(root + "/SC16Lut3", 16, low) && readCube(root + "/SC16Lut4", 16, zero)
                     && readCube(root + "/SC16Lut5", 16, high);
            if (!loaded) {
                __android_log_print(ANDROID_LOG_ERROR, kTag, "GR SC tables missing under %s", kRicohLmt);
                return false;
            }
        }
    }
    float t = std::min(std::abs(value), 100) / 100.0f;
    auto blended = std::make_shared<Cube>(zero);
    const Cube &end = value < 0 ? low : high;
    for (size_t i = 0; i < blended->v.size(); ++i) blended->v[i] += t * (end.v[i] - zero.v[i]);
    stage = [blended](float rgb[3]) {
        float out[3];
        blended->lookup(rgb, out);
        std::copy(out, out + 3, rgb);
    };
    return true;
}

std::atomic<bool> monoPanSelectedFlag{false};
std::atomic<int> monoPanVariantValue{0};

// MonoPan50 (Xiaomi M3): the LMT output is taken back to scene light along the master neutral curve, reduced to grey
// luma (.299 / .587 / .114) and written back as a grey HLG signal along the same curve (no tone change). The M3
// Gamma1774 tone, the vignette and the grain are applied to that grey frame in monopan_grain.cpp, in float with the
// 10-bit codes dithered: the tone stretches the highlights, and a table stage would leave holes between the codes.
float interpolate(const float *table, int count, float position) {
    position = std::clamp(position, 0.0f, float(count - 1));
    int i = std::min(static_cast<int>(position), count - 2);
    return table[i] + (table[i + 1] - table[i]) * (position - i);
}

// The preview (resize2Rgb, the Java half of the preview table) has no frame hook behind it: its stage carries the tone
// itself, as a table, with the grain's own tone shift. The capture's stage only turns grey.
thread_local bool previewStages = false;

void monoPanStage(float rgb[3]) {
    float luma = 0;
    constexpr float weights[3] = {0.299f, 0.587f, 0.114f};
    for (int c = 0; c < 3; ++c) luma += weights[c] * interpolate(kSoftHlgToScene, kSoftCurveN, rgb[c] * (kSoftCurveN - 1));
    float grey;
    if (previewStages) {
        float code = interpolate(kM3Gamma, kM3GammaN, luma * (kM3GammaN - 1));
        const float *shift = kM3GrainShift[monoPanVariantValue.load() == 2 ? 1 : 0];
        code = std::clamp(code + interpolate(shift, 256, code * 255.0f) / 255.0f, 0.0f, 1.0f);
        grey = interpolate(kM3HlgOfDisplay, kM3DisplayN, code * (kM3DisplayN - 1));
    } else {
        float lo = std::exp2(kSoftLog2SceneMin);
        grey = luma <= lo ? std::max(luma, 0.0f) / lo * kSoftSceneToHlg[0]
                          : interpolate(kSoftSceneToHlg, kSoftCurveN,
                                        (std::log2(luma) - kSoftLog2SceneMin) / (kSoftLog2SceneMax - kSoftLog2SceneMin) * (kSoftCurveN - 1));
    }
    rgb[0] = rgb[1] = rgb[2] = grey;
}


std::shared_ptr<const Slots> build(const int values[kParamCount]) {
    auto built = std::make_shared<Slots>();
    Stage stage;
    if (values[kContrast] != 0 && contrastStage(values[kContrast], stage)) built->pre.push_back(stage);
    // 彩色 Fx 蓝: 0..100 (Fujifilm 弱 / 强 at about 50 / 100).
    if (values[kFxBlue] > 0) {
        float amount = static_cast<float>(std::min(values[kFxBlue], 100));
        built->post.push_back([amount](float rgb[3]) { fxblue::apply(amount, rgb); });
    }
    if (values[kMonoPan] > 0) built->post.push_back(monoPanStage);
    monoPanSelectedFlag = values[kMonoPan] > 0;
    monoPanVariantValue = values[kMonoPan];
    if (values[kGrSaturation] != 0 && grSaturationStage(values[kGrSaturation], stage))
        built->grPost.push_back(stage);
    return built;
}

void run(const std::vector<Stage> &stages, float rgb[3]) {
    for (const Stage &stage : stages) stage(rgb);
}

// Applies the stages to entries [begin, end) of a planar cube of `count` entries, src to dst.
// An initializer_list keeps this off the heap: the preview calls it four times per frame.
void applyPlanar(std::initializer_list<const std::vector<Stage> *> chain, const float *src, float *dst,
                 int count, int begin, int end) {
    for (int i = begin; i < end; ++i) {
        float rgb[3] = {src[i], src[i + count], src[i + 2 * count]};
        for (const auto *stages : chain) run(*stages, rgb);
        dst[i] = rgb[0];
        dst[i + count] = rgb[1];
        dst[i + 2 * count] = rgb[2];
    }
}

void applyInterleaved(const std::vector<Stage> &stages, float *rgb, int begin, int end) {
    for (int i = begin; i < end; ++i) run(stages, rgb + 3 * i);
}

// ---- capture ----

using Resize = uintptr_t (*)(void *, float *, float *, float *, int, int);
using Load3D = uintptr_t (*)(void *, float *, void *, int);
Resize originalResize;
Load3D originalLoad3D;

float *field(void *object, size_t offset) {
    return *reinterpret_cast<float **>(static_cast<char *>(object) + offset);
}

// Scratch for the pre/post stages. These run per frame -- resize2Rgb four times per preview frame, on
// four threads -- so allocating a fresh 3*n^3 block each call churned ~1.7 MB per frame at 33^3 and
// showed up as preview stutter. One buffer per thread, grown in place and reused. The stock merge
// only reads the [begin, end) slice the stages wrote, so stale entries are never observed.
float *scratchFor(std::vector<float> &buffer, size_t n) {
    if (buffer.size() < n) buffer.resize(n);
    return buffer.data();
}
thread_local std::vector<float> captureScratch;
thread_local std::vector<float> previewScratch;

// A GR frame takes the GR stage as Post, on the composed colours; a master frame takes the master
// chain. Never both: the contrast stage is the GR tone curve's own, and would land twice.
const std::vector<Stage> noStages;

struct Chain {
    const std::vector<Stage> &pre;
    const std::vector<Stage> &post;
};

Chain chainFor(const Slots &slots, bool gr) {
    return gr ? Chain{noStages, slots.grPost} : Chain{slots.pre, slots.post};
}

// One line per process: proof that the capture path reached the GR stage, and through which entry.
// The two backends do not agree on it — the X9 engine merges in BasicTone::MergeLutTet_resize, the
// X10 palette in BasicTone_OGL::load3DLut — so both report rather than leaving the log silent on
// whichever one the running device happens to use.
void announceGrMerge(const BasicToneLayout *layout, const Chain &chain, const char *entry) {
    static std::atomic<bool> announced{false};
    if (announced.exchange(true)) return;
    __android_log_print(ANDROID_LOG_INFO, kTag, "GR capture merge via %s on %s: LMT +%#zx, %d stages",
                        entry, layout == &kX10Layout ? "X10 palette" : "X9 engine", layout->lmt,
                        static_cast<int>(chain.post.size()));
}

uintptr_t resize(void *object, float *src, float *lut, float *dst, int nSrc, int nLut) {
    const BasicToneLayout *layout = activeLayout.load();
    auto active = slots();
    const bool gr = basicToneGrFrame();
    const Chain chain = chainFor(*active, gr);
    if (!layout || (chain.pre.empty() && chain.post.empty()) || src != field(object, layout->lmt)) {
        return originalResize(object, src, lut, dst, nSrc, nLut);
    }
    if (gr) announceGrMerge(layout, chain, "resize");
    int count = nSrc * nSrc * nSrc;
    float *input = scratchFor(captureScratch, 3 * static_cast<size_t>(count));
    if (lut == field(object, layout->sc)) {
        applyPlanar({&chain.pre}, src, input, count, 0, count);
        uintptr_t result = originalResize(object, input, lut, dst, nSrc, nLut);
        applyPlanar({&chain.post}, dst, dst, count, 0, count);
        return result;
    }
    if (lut == field(object, layout->odt)) {
        applyPlanar({&chain.pre, &chain.post}, src, input, count, 0, count);
        return originalResize(object, input, lut, dst, nSrc, nLut);
    }
    return originalResize(object, src, lut, dst, nSrc, nLut);
}

uintptr_t load3D(void *object, float *src, void *dst, int n) {
    const BasicToneLayout *layout = activeLayout.load();
    auto active = slots();
    const bool gr = basicToneGrFrame();
    const Chain chain = chainFor(*active, gr);
    if (!layout || (chain.pre.empty() && chain.post.empty()) || src != field(object, layout->lmt)) {
        return originalLoad3D(object, src, dst, n);
    }
    int count = n * n * n;
    if (gr) announceGrMerge(layout, chain, "load3D");
    float *input = scratchFor(captureScratch, 3 * static_cast<size_t>(count));
    applyPlanar({&chain.pre, &chain.post}, src, input, count, 0, count);
    return originalLoad3D(object, input, dst, n);
}

// ---- path probe ----
//
// The GR preview composes its table through some other entry than the master one on some builds;
// these wrappers only count calls (persist.omnicam.lutprobe=1) so a run says which. They never
// change an argument.
std::atomic<int> probeCounts[6];

void probeLog(int which, const char *name) {
    static char flag[PROP_VALUE_MAX] = {0};
    if (flag[0] == 0 && __system_property_get("persist.omnicam.lutprobe", flag) <= 0) flag[0] = '0';
    if (flag[0] != '1') return;
    int n = ++probeCounts[which];
    if (n <= 3 || n % 200 == 0)
        __android_log_print(ANDROID_LOG_INFO, "LutProbe", "%s calls=%d", name, n);
}

// ---- preview ----

using Resize2Rgb = uintptr_t (*)(float *, float *, float *, int, int, int, int);
Resize2Rgb originalResize2Rgb;
// Which mode's table is being composed: 0 none, 1 master, 2 GR (MasterLutSlots.PreviewKind).
std::atomic<int> previewKind{0};
std::atomic<bool> previewApplied{false};

uintptr_t resize2Rgb(float *src, float *lut, float *dst, int nSrc, int nLut, int begin, int end) {
    probeLog(4, "MergeLutTet_resize2rgb");
    int kind = previewKind.load();
    auto active = slots();
    // GR's preview table is saturated in its Java producer (GrToneParams); a native stage here
    // would run on the same table a second time.
    const Chain chain = kind == 1 ? Chain{active->pre, active->post} : Chain{noStages, noStages};
    if (kind == 0 || (chain.pre.empty() && chain.post.empty())) {
        return originalResize2Rgb(src, lut, dst, nSrc, nLut, begin, end);
    }
    previewApplied.store(true);
    previewStages = true;
    int count = nSrc * nSrc * nSrc;
    // Each call reads only its own [begin, end) of the three planes, and the buffer is per thread.
    float *input = scratchFor(previewScratch, 3 * static_cast<size_t>(count));
    applyPlanar({&chain.pre}, src, input, count, begin, end);
    uintptr_t result = originalResize2Rgb(input, lut, dst, nSrc, nLut, begin, end);
    applyInterleaved(chain.post, dst, begin, end);
    previewStages = false;
    return result;
}

}  // namespace

bool monoPanSelected() { return monoPanSelectedFlag; }

int monoPanVariant() { return monoPanVariantValue; }

// ---- path probe wrappers ----
namespace {
uintptr_t (*originalResize4)(float *, float *, float *, int, int, int, int);
uintptr_t (*originalMerge2rgb)(void *, float *, float *, float *, int, int);
uintptr_t (*originalV2Merge2rgb)(void *, float *, float *, float *, int, int);
uintptr_t (*originalV2MergePlanar)(void *, float *, float *, int, int);

uintptr_t probeResize4(float *src, float *lut, float *dst, int a, int b, int c, int d) {
    probeLog(0, "MergeLutTet_resize");
    return originalResize4(src, lut, dst, a, b, c, d);
}
uintptr_t probeMerge2rgb(void *self, float *src, float *lut, float *dst, int a, int b) {
    probeLog(1, "Param_BasicTone_CPU::MergeLutTet2rgb");
    return originalMerge2rgb(self, src, lut, dst, a, b);
}
uintptr_t probeV2Merge2rgb(void *self, float *src, float *lut, float *dst, int a, int b) {
    probeLog(2, "Param_BasicTone_CPU_V2::MergeLutTet2rgb");
    return originalV2Merge2rgb(self, src, lut, dst, a, b);
}
uintptr_t probeV2MergePlanar(void *self, float *src, float *lut, int a, int b) {
    probeLog(3, "Param_BasicTone_CPU_V2::MergeLutTet");
    return originalV2MergePlanar(self, src, lut, a, b);
}
}  // namespace

const BasicToneLayout *basicToneLayout(const char *libraryName, void *handle) {
    if (!libraryName) return nullptr;
    const bool x9Name = std::strstr(libraryName, "libBasicTonePhotoX9.so") != nullptr;
    const bool genericName = std::strstr(libraryName, "libBasicTonePhoto.so") != nullptr;
    if (!x9Name && !genericName) return nullptr;

    // 同一个 soname 在不同固件上可能采用 compact / wide 两种对象布局。只看 soname
    // 会让旧 PKJ110 的 compact 库按 wide 偏移写 cacheKey，存在越界和错误分配风险。
    // SCLutMalloc 的前 15 条指令在各代间保持稳定，只有 adrp/add 的页内地址及
    // ldrsw 的成员偏移会变；分别校验固定指令和最后一条 ldrsw 的立即数。
    void *symbol = handle ? dlsym(handle, "_ZN9BasicTone11SCLutMallocEv") : nullptr;
    if (!symbol) return nullptr;
    const auto *words = static_cast<const uint32_t *>(symbol);
    const bool prologue =
        words[0] == 0xa9bc7bfdU && words[1] == 0xf9000bfcU &&
        words[2] == 0x910003fdU && words[3] == 0xa90257f6U &&
        words[4] == 0xa9034ff4U && words[5] == 0xd10843ffU &&
        words[6] == 0xd53bd056U && words[8] == 0xf94016c8U &&
        words[10] == 0xaa0003f3U && words[11] == 0x528005e1U &&
        words[12] == 0x52800362U && words[13] == 0xf81f83a8U;
    if (!prologue) return nullptr;
    const uint32_t countLoad = words[14];
    // compact: ldrsw x8, [x0, #0xcb0]；wide: ldrsw x8, [x0, #0xeb0]。
    if (countLoad == 0xb98cb008U) return &kX9Layout;
    if (countLoad == 0xb98eb008U && genericName && !x9Name) return &kX10Layout;
    return nullptr;
}

void onLibraryLoadedForLutSlots(HookFunction hook, const char *name, void *handle) {
    // The capture half walks BasicTone's own fields, so it needs the layout of the backend that is
    // actually loaded. Each build ships one: the X9 Ultra the X9 engine, the X8 Ultra the X10
    // palette build (dlopened on the first capture). Whichever arrives first owns the hooks; the
    // other is never used for capture on that device.
    const BasicToneLayout *layout = basicToneLayout(name, handle);
    if (layout && !originalResize) {
        activeLayout.store(layout);
        hookExport(hook, handle, "_ZN9BasicTone18MergeLutTet_resizeEPfS0_S0_ii",
                   reinterpret_cast<void *>(resize), reinterpret_cast<void **>(&originalResize), kTag);
        hookExport(hook, handle, "_ZN13BasicTone_OGL9load3DLutIDhEEiPfPT_i",
                   reinterpret_cast<void *>(load3D), reinterpret_cast<void **>(&originalLoad3D), kTag);
        hookExport(hook, handle, "_Z18MergeLutTet_resizePfS_S_iiii",
                   reinterpret_cast<void *>(probeResize4),
                   reinterpret_cast<void **>(&originalResize4), "LutProbe");
        hookExport(hook, handle, "_ZN19Param_BasicTone_CPU14MergeLutTet2rgbEPfS0_S0_ii",
                   reinterpret_cast<void *>(probeMerge2rgb),
                   reinterpret_cast<void **>(&originalMerge2rgb), "LutProbe");
        hookExport(hook, handle, "_ZN22Param_BasicTone_CPU_V215MergeLutTet2rgbEPfS0_S0_ii",
                   reinterpret_cast<void *>(probeV2Merge2rgb),
                   reinterpret_cast<void **>(&originalV2Merge2rgb), "LutProbe");
        hookExport(hook, handle, "_ZN22Param_BasicTone_CPU_V011MergeLutTetEPfS0_ii",
                   reinterpret_cast<void *>(probeV2MergePlanar),
                   reinterpret_cast<void **>(&originalV2MergePlanar), "LutProbe");
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "capture hooks on %s: LMT +%#zx SC +%#zx ODT +%#zx key +%#zx", name,
                            layout->lmt, layout->sc, layout->odt, layout->cacheKey);
    } else if (std::strstr(name, "libCombineLut.so") && !originalResize2Rgb) {
        hookExport(hook, handle, "_Z22MergeLutTet_resize2rgbPfS_S_iiii",
                   reinterpret_cast<void *>(resize2Rgb), reinterpret_cast<void **>(&originalResize2Rgb), kTag);
        __android_log_print(ANDROID_LOG_INFO, kTag, "libCombineLut dispatch: hook=%s",
                            originalResize2Rgb ? "ok" : "MISSING");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_local_jiege_hook_masterlut_MasterLutSlots_nativeSetParams(JNIEnv *env, jclass, jintArray values) {
    int params[kParamCount] = {};
    jsize length = std::min<jsize>(env->GetArrayLength(values), kParamCount);
    env->GetIntArrayRegion(values, 0, length, params);
    auto built = build(params);
    std::lock_guard<std::mutex> lock(slotsMutex);
    current = built;
}

extern "C" JNIEXPORT void JNICALL
Java_local_jiege_hook_masterlut_MasterLutSlots_nativePreviewBegin(JNIEnv *, jclass, jint kind) {
    previewApplied.store(false);
    static int last = -1;
    if (kind != last) {
        last = kind;
        __android_log_print(ANDROID_LOG_INFO, kTag, "preview composition kind=%d", kind);
    }
    previewKind.store(kind);
}

// The returned preview table (interleaved RGB, size³ entries). When the stock skipped the merge (every
// stock adjustment at zero) it is the LMT itself, and the slots apply as Post(Pre()).
extern "C" JNIEXPORT void JNICALL
Java_local_jiege_hook_masterlut_MasterLutSlots_nativePreviewEnd(JNIEnv *env, jclass, jfloatArray table, jint size) {
    int kind = previewKind.exchange(0);
    auto active = slots();
    const Chain chain = kind == 1 ? Chain{active->pre, active->post} : Chain{noStages, noStages};
    if (kind == 0 || previewApplied.load() || !table || (chain.pre.empty() && chain.post.empty())) return;
    jsize count = size * size * size;
    if (env->GetArrayLength(table) < 3 * count) return;
    // Pin instead of copy: the table is 3*n^3 floats (431 KB at 33^3) and this runs on every preview
    // composition. The critical section holds no JNI call and no allocation -- two arithmetic passes
    // over the pinned block -- so it is a few hundred microseconds at worst.
    jfloat *rgb = static_cast<jfloat *>(env->GetPrimitiveArrayCritical(table, nullptr));
    bool critical = rgb != nullptr;
    if (!rgb) rgb = env->GetFloatArrayElements(table, nullptr);
    if (!rgb) return;
    previewStages = true;
    applyInterleaved(chain.pre, rgb, 0, count);
    applyInterleaved(chain.post, rgb, 0, count);
    previewStages = false;
    if (critical) env->ReleasePrimitiveArrayCritical(table, rgb, 0);
    else env->ReleaseFloatArrayElements(table, rgb, 0);
}
