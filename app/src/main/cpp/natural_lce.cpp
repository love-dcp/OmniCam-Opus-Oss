// Natural photo mode: "关闭局部对比度增强（LCE）" / "关闭长焦反差增强" (settings: NaturalMode.java).
//
// Both switches used to edit conf_tuning_params.json, and on the Find X8 Ultra that does nothing:
// its TMCParamsSet has no lceStrength / lceStrengthFace / highZoomLceContrastParam key, so there
// was nothing to rewrite. The strength does not come from the json on this build at all -- it
// reaches the algorithm as a scalar argument of the OpenCL kernels that build and apply the LCE
// layer, and those kernels ship inside libOPAlgoCamHybridRaw.so. All of them are additive or
// multiplicative on the detail layer, so zero is exactly "no enhancement" (unlike the GTM gain,
// where zero would flatten the picture):
//
//   lce_enhance_apply_fp16_c1(src, dst, lce, detail, res, face, skin, sky, str, strFace, strSkin)
//       lceVal = ((1 - face) * str + (face - skin) * strFace + skin * strSkin) * lceVal;
//       dstVal = dstVal + lceVal;
//   lce_enhance_modulation_fp16_c1(base, fused, lce, posCurve, negCurve, gray, thr, scale, lceStr)
//       lce[idx] = lceRes * lceStr;
//   TMCEF1_lce_enhance(..., backEN, clothEN, ...)
//       detailVal = detailVal * (backMask * wgtBack * backEN + clothMask * wgtCloth * clothEN);
//
// The interception sits at the ICD loader (libOpenCL.so), not at the CLApi dispatch table: those
// offsets are per-build (they differ between the X9 engine and the X10 palette libraries), while
// clCreateKernel / clSetKernelArg are the same ABI everywhere. clCreateKernel records what each
// kernel handle is; clSetKernelArg swaps a zeroed scalar in for the strength arguments of the three
// kernels above. Every other kernel, and every argument not in that list, is passed through
// untouched, so no other mode and no other stage of the pipeline can be affected.
//
// The flag is read at most twice a second, and the whole path is a single atomic load when the
// switch is off: this runs for every kernel argument the camera sets, preview included.
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <elf.h>
#include <link.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include "native_hooks.h"

namespace {

constexpr char kTag[] = "NaturalLce";
constexpr char kLibraryName[] = "libOpenCL.so";
// The only consumer of those kernels in this process; its load is the cue to reach the loader.
constexpr char kConsumerName[] = "libOPAlgoCamHybridRaw.so";
constexpr char kFlagLce[] = "/data/user/0/com.oplus.camera/files/jiege/natural/lce_off";
constexpr char kFlagProbe[] = "persist.omnicam.oclprobe";

using CreateKernel = void *(*)(void *, const char *, int *);
using SetArg = int (*)(void *, unsigned, size_t, const void *);
using ReleaseKernel = int (*)(void *);

CreateKernel originalCreateKernel;
SetArg originalSetArg;
ReleaseKernel originalReleaseKernel;

enum Kind : unsigned {
    kOther = 0,
    kLceApply,       // lce_enhance_apply_*: str, strFace, strSkin
    kLceModulation,  // lce_enhance_modulation_*: lceStr
    kTmcef1,         // TMCEF1_lce_enhance: backEN, clothEN
    kKindCount
};

// Argument positions that carry a strength or an enable flag, 0xff = unused.
constexpr unsigned char kStrengthArgs[kKindCount][3] = {
    {0xff, 0xff, 0xff},  // kOther
    {8, 9, 10},          // kLceApply
    {8, 0xff, 0xff},     // kLceModulation
    {12, 13, 0xff},      // kTmcef1
};

// handle -> kind. Direct mapped and lock free: a collision only makes a later kernel miss, which
// leaves it untouched (the safe direction). The handle is kept in the low 52 bits and the kind in
// the top byte of one atomic word, so a lookup is a single load and never sees a torn pair.
constexpr size_t kCacheSlots = 1024;
std::atomic<uint64_t> kernelCache[kCacheSlots];
constexpr uint64_t kHandleMask = (1ULL << 52) - 1;

size_t cacheIndex(const void *handle) {
    uint64_t h = reinterpret_cast<uintptr_t>(handle);
    h ^= h >> 33;
    h *= 0xff51afd7ed558ccdULL;
    h ^= h >> 29;
    return static_cast<size_t>(h) & (kCacheSlots - 1);
}

void remember(void *handle, Kind kind) {
    if (!handle || kind == kOther) return;
    uint64_t packed = (reinterpret_cast<uintptr_t>(handle) & kHandleMask) | (static_cast<uint64_t>(kind) << 56);
    kernelCache[cacheIndex(handle)].store(packed, std::memory_order_release);
}

Kind recall(const void *handle) {
    if (!handle) return kOther;
    uint64_t packed = kernelCache[cacheIndex(handle)].load(std::memory_order_acquire);
    if ((packed & kHandleMask) != (reinterpret_cast<uintptr_t>(handle) & kHandleMask)) return kOther;
    return static_cast<Kind>(packed >> 56);
}

Kind classify(const char *name) {
    if (!name) return kOther;
    // Variants differ only in element type; the argument order is the same in every one of them.
    if (std::strncmp(name, "lce_enhance_apply", 17) == 0) return kLceApply;
    if (std::strncmp(name, "lce_enhance_modulation", 22) == 0) return kLceModulation;
    if (std::strcmp(name, "TMCEF1_lce_enhance") == 0) return kTmcef1;
    return kOther;
}

// Names already logged, as a bloom filter: bounded memory, no allocation on the hot path.
// 256 words (2 KB) for 64-bit hashes: at a few hundred kernel names the false positive rate stays
// low enough that no family gets silently dropped.
std::atomic<uint64_t> seenNames[256];

bool firstSight(const char *name) {
    uint32_t hash = 2166136261u;
    for (const char *p = name; *p; ++p) hash = (hash ^ static_cast<unsigned char>(*p)) * 16777619u;
    size_t word = (hash >> 6) & 255;
    uint64_t bit = 1ULL << (hash & 63);
    uint64_t old = seenNames[word].fetch_or(bit, std::memory_order_relaxed);
    return (old & bit) == 0;
}

// Name groups. The bloom filter above loses names, so the probe also counts by family: that shows
// which pipeline is running (depth, semantic, TMC/LCE, super-resolution) without listing hundreds
// of individual kernels.
struct Family {
    const char *prefix;
    std::atomic<uint64_t> count;
};

constexpr size_t kFamilyCount = 12;
Family families[kFamilyCount] = {
    {"lce", {0}},          // lce_enhance_*, TMCEF1_lce_enhance
    {"tmce", {0}},         // tmc_*
    {"tele", {0}},         // tele / contrast
    {"generate", {0}},     // generate_* (LCE detail generation)
    {"gan", {0}},          // gan / sr / jdd
    {"depth", {0}},        // dpt / depth
    {"awb", {0}},          // awb
    {"bilateral", {0}},
    {"raw", {0}},
    {"hdr", {0}},
    {"tone", {0}},
    {"hybrid", {0}},
};

void countFamily(const char *name) {
    for (Family &f : families) {
        size_t len = std::strlen(f.prefix);
        if (strncasecmp(name, f.prefix, len) == 0) {
            f.count.fetch_add(1, std::memory_order_relaxed);
            return;
        }
    }
}

void reportFamiliesOnce() {
    static std::atomic<bool> done{false};
    if (!done.exchange(true)) return;
    for (const Family &f : families) {
        uint64_t n = f.count.load();
        if (n) __android_log_print(ANDROID_LOG_INFO, kTag, "family %-9s %llu", f.prefix,
                                   static_cast<unsigned long long>(n));
    }
}

std::atomic<bool> lceOff{false};
std::atomic<bool> probe{false};

// One line per kernel kind, ever (the creation path used to log on every creation, which a pipeline
// that builds kernels per frame turns into a logcat write per frame).
std::atomic<bool> kindReported[kKindCount];
// The ICD hook is retried a bounded number of times: each attempt walks the loaded objects.
std::atomic<int> icdAttempts{0};

// Call counters. The loader's clCreateKernel is a tail-call stub into the ICD, so an inline hook on
// it has to be reached through the same pointer the algorithm library's dlsym handed out; these
// numbers say whether that is actually the path in use.
std::atomic<uint64_t> createCalls{0};
std::atomic<uint64_t> setArgCalls{0};
std::atomic<uint64_t> releaseCalls{0};

// The ICD hook is installed from two cues (library load and the first kernel creation), so both
// need to see it.
std::atomic<bool> icdHooked{false};
HookFunction icdHookFn;
void installIcdDriver(HookFunction hook);

// At most once per 1024 call sites. The fast path is one relaxed add; the flags themselves are read
// only when that counter wraps. A clock_gettime per argument set was measurable on the preview
// thread and bought nothing: at a few hundred clSetKernelArg per frame the wrap still lands within a
// couple of frames.
std::atomic<uint32_t> flagTicks{0};

void refreshFlags() {
    if ((flagTicks.fetch_add(1, std::memory_order_relaxed) & 1023u) != 0) return;
    lceOff.store(access(kFlagLce, F_OK) == 0, std::memory_order_relaxed);
    char value[8] = {};
    probe.store(__system_property_get(kFlagProbe, value) > 0 && value[0] == '1', std::memory_order_relaxed);
}

// Counts are printed once, a few seconds after the first call, so the log shows whether the hook
// was reached at all and by which entry point.
void reportCountersOnce() {
    __android_log_print(ANDROID_LOG_INFO, kTag, "counters: create=%llu setArg=%llu release=%llu",
                        static_cast<unsigned long long>(createCalls.load()),
                        static_cast<unsigned long long>(setArgCalls.load()),
                        static_cast<unsigned long long>(releaseCalls.load()));
    reportFamiliesOnce();
}

// One line per (kernel, argument) so a capture proves the substitution happened.
std::atomic<bool> reported[kKindCount][3];

const char *kindName(Kind kind) {
    switch (kind) {
        case kLceApply: return "lce_enhance_apply";
        case kLceModulation: return "lce_enhance_modulation";
        case kTmcef1: return "TMCEF1_lce_enhance";
        default: return "other";
    }
}

void *hookedCreateKernel(void *program, const char *name, int *error) {
    if (probe.load(std::memory_order_relaxed)) {
        createCalls.fetch_add(1, std::memory_order_relaxed);
        if (createCalls.load(std::memory_order_relaxed) == 500) reportCountersOnce();
    }
    // The ICD is mapped by the loader on the first CL call, so this is the earliest point where its
    // internal entry points exist. Retry a bounded number of times -- each retry walks the loaded
    // objects, which is a loader lock away from the capture thread.
    if (icdHookFn && !icdHooked.load(std::memory_order_relaxed) && icdAttempts.fetch_add(1) < 8) {
        installIcdDriver(icdHookFn);
    }
    void *kernel = originalCreateKernel(program, name, error);
    if (!kernel) return kernel;
    const Kind kind = classify(name);
    remember(kernel, kind);
    if (kind != kOther) {
        if (!kindReported[kind].exchange(true)) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "LCE kernel %s seen", kindName(kind));
        }
    } else if (probe.load(std::memory_order_relaxed) && name) {
        countFamily(name);
        if (firstSight(name)) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "kernel %s", name);
        }
    }
    return kernel;
}

int hookedReleaseKernel(void *kernel) {
    if (probe.load(std::memory_order_relaxed)) releaseCalls.fetch_add(1, std::memory_order_relaxed);
    // Clear the slot: a released handle can be handed out again for a different kernel, and a stale
    // entry would zero arguments that belong to something else.
    if (kernel) kernelCache[cacheIndex(kernel)].store(0, std::memory_order_release);
    return originalReleaseKernel(kernel);
}

int hookedSetArg(void *kernel, unsigned index, size_t size, const void *value) {
    refreshFlags();
    if (!lceOff.load(std::memory_order_relaxed) || size == 0 || size > 64) {
        return originalSetArg(kernel, index, size, value);
    }
    const Kind kind = recall(kernel);
    if (kind == kOther) return originalSetArg(kernel, index, size, value);
    bool strength = false;
    for (unsigned char slot : kStrengthArgs[kind]) {
        if (slot == index) { strength = true; break; }
    }
    if (!strength) return originalSetArg(kernel, index, size, value);
    // Zeros are zeros whatever the scalar type is, so the caller's size is kept and only the payload
    // is replaced.
    static const unsigned char zeros[64] = {};
    for (unsigned i = 0; i < 3; ++i) {
        if (kStrengthArgs[kind][i] != index) continue;
        if (!reported[kind][i].exchange(true)) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "%s arg %u -> 0 (%zu B)", kindName(kind), index, size);
        }
        break;
    }
    return originalSetArg(kernel, index, size, zeros);
}

// The algorithm builds its own OpenCL dispatch table with dlsym and friends (CLApi::initApis logs
// exactly that), so the hook has to land on the same copy the lookup hands out.
//
// Resolving it is the awkward part. This module is loaded into the app's classloader namespace,
// where neither dlsym(RTLD_DEFAULT) nor a RTLD_NOLOAD probe of the vendor library reaches
// /vendor/lib64/libOpenCL.so -- both come back empty. And this runs from inside the module's own
// dlopen hook, so calling dlopen (or anything that takes the linker's lock) here recurses until the
// stack runs out: the process died in a dlopen -> onLibraryLoaded -> resolve -> dlopen loop.
//
// So the address is read straight out of the mapped image: dl_iterate_phdr gives the load bias,
// the in-memory dynamic table gives the symbol. No loader call, no namespace.
// Load bias of a mapped library. dl_iterate_phdr is used instead of parsing /proc/self/maps:
// it hands back the bias directly, and it works for libraries the loader has already mapped in a
// namespace of its own.
struct BaseFinder {
    const char *needle;
    uintptr_t base;
};

int findBase(dl_phdr_info *info, size_t, void *data) {
    auto *finder = static_cast<BaseFinder *>(data);
    if (!info->dlpi_name || !std::strstr(info->dlpi_name, finder->needle)) return 0;
    finder->base = info->dlpi_addr;
    return 1;  // stop at the first match
}

uintptr_t mappedBase(const char *needle) {
    BaseFinder finder{needle, 0};
    dl_iterate_phdr(findBase, &finder);
    return finder.base;
}

// Symbol count of a GNU hash table, which is what Android's linker emits by default (no DT_HASH
// on most system libraries). The header is nbuckets, symoffset, bloom_size, bloom_shift followed by
// bloom_size 64-bit words and nbuckets 32-bit buckets; the highest bucket + the length of its chain
// is the last symbol index.
size_t gnuHashSymbolCount(const uint32_t *hash) {
    uint32_t buckets = hash[0];
    uint32_t symoffset = hash[1];
    uint32_t bloomSize = hash[2];
    const uint32_t *bucket = hash + 4 + bloomSize * 2;
    uint32_t best = 0;
    for (uint32_t i = 0; i < buckets; ++i) {
        if (bucket[i] > best) best = bucket[i];
    }
    if (best < symoffset) return symoffset;
    const uint32_t *chain = bucket + buckets;
    uint32_t index = best;
    // A chain entry with bit 0 set terminates the bucket's chain.
    while (!(chain[index - symoffset] & 1u)) ++index;
    return static_cast<size_t>(index) + 1;
}

void *lookupInMappedImage(uintptr_t base, const char *symbol) {
    if (!base) return nullptr;
    const auto *header = reinterpret_cast<const Elf64_Ehdr *>(base);
    if (header->e_ident[EI_MAG0] != ELFMAG0 || header->e_ident[EI_CLASS] != ELFCLASS64) return nullptr;
    const auto *phdr = reinterpret_cast<const Elf64_Phdr *>(base + header->e_phoff);
    const Elf64_Dyn *dynamic = nullptr;
    for (int i = 0; i < header->e_phnum; ++i) {
        if (phdr[i].p_type == PT_DYNAMIC) {
            dynamic = reinterpret_cast<const Elf64_Dyn *>(base + phdr[i].p_vaddr);
            break;
        }
    }
    if (!dynamic) return nullptr;
    const Elf64_Sym *symbols = nullptr;
    const char *strings = nullptr;
    size_t count = 0;
    for (const Elf64_Dyn *d = dynamic; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB: symbols = reinterpret_cast<const Elf64_Sym *>(base + d->d_un.d_ptr); break;
            case DT_STRTAB: strings = reinterpret_cast<const char *>(base + d->d_un.d_ptr); break;
            case DT_HASH: count = reinterpret_cast<const uint32_t *>(base + d->d_un.d_ptr)[1]; break;
            case DT_GNU_HASH:
                if (count == 0) count = gnuHashSymbolCount(reinterpret_cast<const uint32_t *>(base + d->d_un.d_ptr));
                break;
            default: break;
        }
    }
    if (!symbols || !strings) return nullptr;
    if (count == 0 || count > 65536) count = 3000;  // libOpenCL exports ~100 entry points; 3000 is slack
    for (size_t i = 1; i < count; ++i) {
        if (symbols[i].st_name == 0) continue;
        if (std::strcmp(strings + symbols[i].st_name, symbol) != 0) continue;
        if (symbols[i].st_value == 0) return nullptr;
        return reinterpret_cast<void *>(base + symbols[i].st_value);
    }
    return nullptr;
}

void *resolveOpenCl(const char *symbol) {
    return lookupInMappedImage(mappedBase(kLibraryName), symbol);
}

void installOne(HookFunction hook, const char *symbol, void *replacement, void **backup) {
    void *address = resolveOpenCl(symbol);
    if (!address) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "symbol not found: %s", symbol);
        return;
    }
    if (hook(address, replacement, backup) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "native hook failed: %s at %p", symbol, address);
        return;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "hooked %s at %p", symbol, address);
}

// The ICD (libOpenCL_adreno.so) does not export the cl* entry points; the loader's stub reaches
// them through a function table filled at runtime. When the loader stub is not the path the
// algorithm takes, the ICD's own internal qCLDrvAPI_* implementations are the real target.
//
// The ICD is mapped by the loader on the first CL call, which can be after the algorithm library
// loaded, so this is retried from several cues until it lands.
void installIcdDriver(HookFunction hook) {
    constexpr char kIcdName[] = "libOpenCL_adreno.so";
    if (icdHooked.load(std::memory_order_relaxed)) return;
    uintptr_t base = mappedBase(kIcdName);
    if (!base) return;
    struct Target {
        const char *symbol;
        void *replacement;
        void **backup;
    };
    static const Target targets[] = {
        {"qCLDrvAPI_clCreateKernel", reinterpret_cast<void *>(hookedCreateKernel),
         reinterpret_cast<void **>(&originalCreateKernel)},
        {"qCLDrvAPI_clSetKernelArg", reinterpret_cast<void *>(hookedSetArg),
         reinterpret_cast<void **>(&originalSetArg)},
        {"qCLDrvAPI_clReleaseKernel", reinterpret_cast<void *>(hookedReleaseKernel),
         reinterpret_cast<void **>(&originalReleaseKernel)},
    };
    for (const Target &t : targets) {
        void *address = lookupInMappedImage(base, t.symbol);
        if (!address) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "ICD symbol not found: %s", t.symbol);
            continue;
        }
        if (hook(address, t.replacement, t.backup) != 0) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "ICD hook failed: %s at %p", t.symbol, address);
            continue;
        }
        __android_log_print(ANDROID_LOG_INFO, kTag, "hooked ICD %s at %p", t.symbol, address);
    }
    icdHookFn = hook;
    icdHooked.store(true, std::memory_order_relaxed);
}

}  // namespace

void onLibraryLoadedForNaturalLce(HookFunction hook, const char *name, void *handle) {
    (void)handle;
    static bool hooked = false;
    if (!name) return;
    if (!std::strstr(name, kConsumerName) && !std::strstr(name, kLibraryName)) return;
    // libOpenCL is usually mapped long before this module registers, so its own load callback never
    // fires; the algorithm library always loads after it, which is the reliable cue.
    if (!originalSetArg) {
        installOne(hook, "clCreateKernel", reinterpret_cast<void *>(hookedCreateKernel),
                   reinterpret_cast<void **>(&originalCreateKernel));
        installOne(hook, "clSetKernelArg", reinterpret_cast<void *>(hookedSetArg),
                   reinterpret_cast<void **>(&originalSetArg));
        installOne(hook, "clReleaseKernel", reinterpret_cast<void *>(hookedReleaseKernel),
                   reinterpret_cast<void **>(&originalReleaseKernel));
    }
    // The ICD is mapped by the loader, so it shows up in the same pass. Hooking its internal
    // qCLDrvAPI_* implementations covers the case where the algorithm resolved the API straight
    // from the driver rather than through the loader's exported stub.
    installIcdDriver(hook);
    hooked = originalSetArg != nullptr;
}
