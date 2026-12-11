// The Leica styles' own auto white balance of a master capture and of the preview; see leica_capture.h.
#include "leica_capture.h"

#include <android/log.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "ccm_dump_source.h"
#include "cl_api.h"
#include "leica_frame.h"
#include "leica_wb.h"
#include "master_core.h"
#include "master_engine.h"
#include "master_math.h"
#include "native_hooks.h"

namespace {

constexpr char kTag[] = "LeicaCapture";
constexpr int kM9 = 1, kM240 = 2, kM10r = 3;
// How far a firmware AWB's illuminant may sit from the frame's own before the frame's point is used. This is also the
// sensor-in-zoom guard: the crop / fused stream changes the window level, and a 494 K shift already renders this desk
// silver / pale at 2X. The old 800 K limit let that frame through.
constexpr double kMaxAwbDeviation = 400.0;
// ProProc metadata and its pass can differ by one step of the ISP's CCM grid. The AWB gains are the stronger identifier
// here: every zoom step gets its own frame statistics even when a digital crop keeps the output size unchanged.
constexpr float kGainAbsTolerance = 0.02f;
constexpr float kGainRelTolerance = 0.0075f;
constexpr int kLuxTolerance = 8;
constexpr auto kPassMaxAge = std::chrono::seconds(15);
constexpr int kM9Windows = 19 * 29;     // the firmware lattice inside its 20 x 30 block grid
constexpr int kM240Windows = 30 * 30;
constexpr int kM10rWindows = 64 * 64;

// One work item per window: the mean of the clip-normalised source over the window, sampled as ProProc samples it.
const char kWindowsKernels[] = R"leica_cl(
float3 leica_window(__global half* src, int srcW, int srcH, int srcStride, float outScaleW, float outScaleH, int offsetX, int offsetY,
                    int dstW, int dstH, float maxValue, int x0, int y0, int wx, int wy) {
    float3 acc = (float3)(0.f);
    for (int dy = 0; dy < wy; dy++) {
        for (int dx = 0; dx < wx; dx++) {
            float2 norm = ((float2)(x0 + dx, y0 + dy) + 0.5f) / (float2)(dstW, dstH);
            float2 at = norm * (float2)(outScaleW, outScaleH) * (float2)(srcW, srcH) + (float2)(offsetX, offsetY);
            float3 v = common_func_resize_bilinear_f16_c3_buf(src, at.x, at.y, srcW, srcH, srcStride);
            acc += clamp(v / maxValue, 0.f, 1.f);
        }
    }
    return acc / (float)(wy * wx);
}

// M9: 551 R/G windows, then the 551 B windows one column left. lattice: 19 rows, 29 R/G columns, 29 B columns.
__kernel void leica_m9_windows(__global half* src, int srcW, int srcH, int srcStride, float outScaleW, float outScaleH,
                               int offsetX, int offsetY, int dstW, int dstH, float maxValue, int wy, int wx,
                               __global const int* lattice, __global float* out) {
    int id = get_global_id(0);
    if (id >= 2 * 551) return;
    int w = id % 551, i = w / 29, j = w % 29;
    int y0 = lattice[i], x0 = id < 551 ? lattice[19 + j] : lattice[48 + j];
    float3 m = leica_window(src, srcW, srcH, srcStride, outScaleW, outScaleH, offsetX, offsetY, dstW, dstH, maxValue, x0, y0, wx, wy);
    vstore4((float4)(m, 0.f), id, out);
}

// M240: 30 x 30 windows. lattice: 30 rows, 30 columns.
__kernel void leica_m240_windows(__global half* src, int srcW, int srcH, int srcStride, float outScaleW, float outScaleH,
                                 int offsetX, int offsetY, int dstW, int dstH, float maxValue, int wy, int wx,
                                 __global const int* lattice, __global float* out) {
    int id = get_global_id(0);
    if (id >= 900) return;
    int y0 = lattice[id / 30], x0 = lattice[30 + id % 30];
    float3 m = leica_window(src, srcW, srcH, srcStride, outScaleW, outScaleH, offsetX, offsetY, dstW, dstH, maxValue, x0, y0, wx, wy);
    vstore4((float4)(m, 0.f), id, out);
}

// M10-R: 64 x 64 windows. lattice: 64 rows, 64 columns.
__kernel void leica_m10r_windows(__global half* src, int srcW, int srcH, int srcStride, float outScaleW, float outScaleH,
                                 int offsetX, int offsetY, int dstW, int dstH, float maxValue, int wy, int wx,
                                 __global const int* lattice, __global float* out) {
    int id = get_global_id(0);
    if (id >= 4096) return;
    int y0 = lattice[id / 64], x0 = lattice[64 + id % 64];
    float3 m = leica_window(src, srcW, srcH, srcStride, outScaleW, outScaleH, offsetX, offsetY, dstW, dstH, maxValue, x0, y0, wx, wy);
    vstore4((float4)(m, 0.f), id, out);
}
)leica_cl";

struct Program {
    clapi::Api api;
    void *program = nullptr, *m9 = nullptr, *m240 = nullptr, *m10r = nullptr;
    explicit Program(clapi::Api a) : api(a) {}
    ~Program() {
        if (m9) api.releaseKernel(m9);
        if (m240) api.releaseKernel(m240);
        if (m10r) api.releaseKernel(m10r);
        if (program) api.releaseProgram(program);
    }
};

// One capture's ProProc pass: the CCM and AWB gains that made the frame's LMT input, its ISP gain and lux flag, and, when the look asks
// for a camera's firmware AWB, that camera's windows of the source (RGB triples, normalised to the sensor clip).
struct Pass {
    std::array<float, 9> ccm;
    std::array<float, 3> gain;
    float ispGain;
    bool luxBlend;
    int model, width, height, luxIndex;
    std::chrono::steady_clock::time_point at;
    std::vector<float> windows;
};

std::mutex mutex;
std::unordered_map<void *, std::unique_ptr<Program>> programs;
    std::deque<void *> programOrder;
    // Contexts are few in practice; the cap only stops the map from keeping one entry per context forever.
    static constexpr size_t kMaxClContexts = 4;

    // Drops the oldest entry without destroying it: releasing kernels of a context that may already be gone is
    // undefined for the driver, so the objects are left to it and only the bookkeeping goes.
    void trim() {
        while (programOrder.size() > kMaxClContexts) {
            auto found = programs.find(programOrder.front());
            if (found != programs.end()) {
                found->second.release();
                programs.erase(found);
            }
            programOrder.pop_front();
        }
    }
bool programFailed = false;
void *lastDst = nullptr;
std::vector<Pass> passes;   // newest last
constexpr size_t kPasses = 12;
// The CCM grid of the ISP: a capture's metadata CCM can be one step off the CCM its ProProc pass applied (another frame of the burst).
constexpr float kCcmStep = 1.0f / 128.0f;

std::unique_ptr<Program> build(const clapi::Api &api, void *context, void *queue) {
    void *device = nullptr;
    if (!clapi::clOk(api.queueInfo(queue, 0x1091, sizeof(device), &device, nullptr), "leica queue device")) return nullptr;
    const std::string source = std::string(kCcmDumpSource) + kWindowsKernels;
    const char *text = source.c_str();
    int error = 0;
    auto built = std::make_unique<Program>(api);
    built->program = api.createProgram(context, 1, &text, nullptr, &error);
    if (!clapi::clOk(error, "leica createProgram")) return nullptr;
    const void *devices[] = {device};
    error = api.buildProgram(built->program, 1, devices,
        "-cl-std=CL2.0 -O3 -cl-mad-enable -cl-single-precision-constant -DCL_KHR_FP16_ENABLE=1 -DCL_PLATFORM_QCOM", nullptr, nullptr);
    if (error != 0) {
        size_t size = 0;
        api.buildInfo(built->program, device, 0x1183, 0, nullptr, &size);
        std::vector<char> log(size + 1);
        api.buildInfo(built->program, device, 0x1183, size, log.data(), nullptr);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "program build failed (%d): %.300s", error, log.data());
        return nullptr;
    }
    built->m9 = api.createKernel(built->program, "leica_m9_windows", &error);
    if (!clapi::clOk(error, "leica createKernel m9")) return nullptr;
    built->m240 = api.createKernel(built->program, "leica_m240_windows", &error);
    if (!clapi::clOk(error, "leica createKernel m240")) return nullptr;
    built->m10r = api.createKernel(built->program, "leica_m10r_windows", &error);
    if (!clapi::clOk(error, "leica createKernel m10r")) return nullptr;
    return built;
}

// A Leica Adobe Standard profile: ColorMatrix from the DCP, ForwardMatrix and HueSatMap from the look file. `skip` is the number of
// bytes between the forward matrices and the HueSatMap header.
bool lookProfile(const char *file, uint32_t kind, size_t before, const leicawb::Mat3 &cm1, const leicawb::Mat3 &cm2,
                 size_t (*skip)(const std::vector<uint8_t> &), leicawb::Profile &p) {
    std::vector<uint8_t> b;
    if (!mastercolor::detail::readFile(mastercolor::engineDir() + "/looks/" + file, b) || b.size() < 16 + before + 72 ||
        std::memcmp(b.data(), "MCOLLOOK", 8) != 0)
        return false;
    uint32_t k;
    std::memcpy(&k, b.data() + 12, 4);
    if (k != kind) return false;
    size_t at = 16 + before;
    float f[18];
    std::memcpy(f, b.data() + at, sizeof(f));
    at += sizeof(f);
    const size_t gap = skip(b);
    if (gap == 0 || at + gap + 16 > b.size()) return false;
    at += gap;
    for (int i = 0; i < 9; i++) p.fm1[i] = f[i], p.fm2[i] = f[9 + i];
    uint32_t hd, sd;
    float t1, t2;
    std::memcpy(&hd, b.data() + at, 4), std::memcpy(&sd, b.data() + at + 4, 4);
    std::memcpy(&t1, b.data() + at + 8, 4), std::memcpy(&t2, b.data() + at + 12, 4);
    at += 16;
    const size_t n = size_t(hd) * sd * 3;
    if (hd < 2 || sd < 2 || at + 8 * n > b.size()) return false;
    p.hs1.resize(n), p.hs2.resize(n);
    std::memcpy(p.hs1.data(), b.data() + at, 4 * n);
    std::memcpy(p.hs2.data(), b.data() + at + 4 * n, 4 * n);
    p.cm1 = cm1, p.cm2 = cm2, p.hasFm = true;
    p.hd = int(hd), p.sd = int(sd), p.t1 = t1, p.t2 = t2;
    return true;
}

struct M9Data {
    bool ok = false;
    leicawb::Profile profile;
    leicawb::M9Awb awb;
};

const M9Data &m9Data() {
    static std::once_flag once;
    static M9Data data;
    std::call_once(once, [] {
        // looks/leica_m9.bin (kind 10): FM1/2, then the colour records and curves and the B&W matrix and curves before the HueSatMap
        // (m9_engine.py).
        std::vector<uint8_t> p3;
        data.ok = lookProfile("leica_m9.bin", 10, 0, leicawb::kM9Cm1, leicawb::kM9Cm2,
                              [](const std::vector<uint8_t> &) { return size_t(360 + 10240 + 36 + 10240); },
                              data.profile) &&
                  mastercolor::detail::readFile(mastercolor::engineDir() + "/m9_awb_p3.bin", p3) && data.awb.load(p3);
        if (!data.ok) __android_log_print(ANDROID_LOG_ERROR, kTag, "M9 profile or AWB block missing");
    });
    return data;
}

struct M240Data {
    bool ok = false;
    leicawb::Profile profile;
    leicawb::M240Awb awb;
};

const M240Data &m240Data() {
    static std::once_flag once;
    static M240Data data;
    std::call_once(once, [] {
        // looks/leica_m240_standard.bin (kind 16): steps, FM1/2, then colorcomp, tone, gamma and saturation before the HueSatMap.
        std::vector<uint8_t> blob;
        data.ok = lookProfile("leica_m240_standard.bin", 16, 4, leicawb::kM240Cm1, leicawb::kM240Cm2,
                              [](const std::vector<uint8_t> &b) {
                                  uint32_t steps;
                                  std::memcpy(&steps, b.data() + 16, 4);
                                  return (steps == 1 || steps == 5) ? size_t(36 + steps * 4096 * 2 + 4096 + steps * 256) : size_t(0);
                              },
                              data.profile) &&
                  mastercolor::detail::readFile(mastercolor::engineDir() + "/m240_awb.bin", blob) && data.awb.load(blob);
        if (!data.ok) __android_log_print(ANDROID_LOG_ERROR, kTag, "M240 profile or AWB block missing");
    });
    return data;
}

struct M10rData {
    bool ok = false;
    leicawb::Profile profile;
    leicawb::M10rFirmware fw;
    leicawb::M10rAwb awb;
};

const M10rData &m10rData() {
    static std::once_flag once;
    static M10rData data;
    std::call_once(once, [] {
        // looks/leica_m10r_color.bin (kind 17): satSteps/tLt/tHt, FM1/2, cmLt/cmHt/xyzToPro/proToSrgb/tw/tone/diffGamma/ycMatrix/satScales before HueSatMap.
        std::vector<uint8_t> lookBlob, awbBlob;
        auto readFw = [&](const std::vector<uint8_t> &b) {
            if (b.size() < 208) return false;
            float tLt = 0, tHt = 0, mat[27]{};
            std::memcpy(&tLt, b.data() + 20, 4), std::memcpy(&tHt, b.data() + 24, 4);
            std::memcpy(mat, b.data() + 100, sizeof(mat));
            data.fw.tLt = tLt, data.fw.tHt = tHt;
            for (int i = 0; i < 9; i++) data.fw.cmLt[i] = mat[i], data.fw.cmHt[i] = mat[9 + i], data.fw.xyzToPro[i] = mat[18 + i];
            return tLt > 0 && tHt > 0 && tLt != tHt;
        };
        data.ok = lookProfile("leica_m10r_color.bin", 17, 12, leicawb::kM10rCm1, leicawb::kM10rCm2,
                              [](const std::vector<uint8_t> &b) {
                                  uint32_t satSteps = 0;
                                  std::memcpy(&satSteps, b.data() + 16, 4);
                                  return (satSteps == 1 || satSteps == 3) ? size_t(127168 + satSteps * 4) : size_t(0);
                              },
                              data.profile) &&
                  mastercolor::detail::readFile(mastercolor::engineDir() + "/looks/leica_m10r_color.bin", lookBlob) && readFw(lookBlob) &&
                  mastercolor::detail::readFile(mastercolor::engineDir() + "/m10r_awb.bin", awbBlob) && data.awb.load(awbBlob);
        if (!data.ok) __android_log_print(ANDROID_LOG_ERROR, kTag, "M10-R profile or AWB block missing");
    });
    return data;
}

const char *modelName(int model) {
    return model == kM9 ? "M9" : model == kM240 ? "M240" : model == kM10r ? "M10-R" : "Leica";
}

// A crop can make the firmware AWB lock onto a warm object filling the frame even though the camera's own metadata CCT
// has not changed. Do not replace that bad result with another plane point: the M240 / M10-R Kelvin points are not the
// frame's profile white and render the desk silver at telephoto crop stops. Reject the point instead; the Leica style
// then follows the frame's own white, exactly as an unbaked preview does.
bool acceptSolvedPoint(int model, const mastercolor::Key &key, const leicawb::Vec3 &white) {
    double solvedCct = 0, solvedDuv = 0;
    leicawb::cctDuv(white, solvedCct, solvedDuv);
    if (!(key.cct > 0) || std::fabs(solvedCct - key.cct) <= kMaxAwbDeviation) return true;
    __android_log_print(ANDROID_LOG_WARN, kTag,
                        "%s AWB %.0fK is %.0fK from the frame's %dK: rejecting the plane point and following the frame white",
                        modelName(model), solvedCct, std::fabs(solvedCct - key.cct), key.cct);
    return false;
}

// The model's AWB on scene-referred sensor RGB windows (the frame's 18 % grey at 0.18), run once on the windows bridged under the scene
// light: the frame's own white (its AWB gains on the sensor RGB, as the "frame" mode). bv: the frame's AEC BV (aecFrameBv).
bool solve(int model, const leicawb::Profile &src, const float *windows, const mastercolor::Key &key, double bv,
           bool preview, const std::array<float, 3> &frameGain, leicawb::Vec3 &white, int &x, int &y) {
    if (!(frameGain[0] > 0 && frameGain[1] > 0 && frameGain[2] > 0)) return false;
    const leicawb::Vec3 scene = src.whiteOfNeutral({double(frameGain[1]) / frameGain[0], 1.0, double(frameGain[1]) / frameGain[2]});
    const int bvQ8 = std::isfinite(bv) ? int(std::lround(bv * 256.0)) : 1500;
    const int hsmRounds = mastercolor::leicaHsmRounds(preview ? mastercolor::Path::Preview : mastercolor::Path::Main);
    if (model == kM9) {
        const M9Data &m9 = m9Data();
        if (!m9.ok) return false;
        const double k = mastercolor::leicaExposure(key, mastercolor::kM9BaselineEv);
        leicawb::M9Result r = leicawb::m9Auto(src, m9.profile, m9.awb, windows, windows + size_t(kM9Windows) * 3, scene, k, bvQ8, true,
                                              leicawb::kM9ReferenceBody, 0, hsmRounds);
        white = m9.profile.whiteOfNeutral({1.0 / r.gain[0], 1.0 / r.gain[1], 1.0 / r.gain[2]}), x = r.x, y = r.y;
        return acceptSolvedPoint(model, key, white);
    }
    if (model == kM240) {
        const M240Data &m240 = m240Data();
        if (!m240.ok) return false;
        const double k = mastercolor::leicaExposure(key, mastercolor::kM240BaselineEv);
        const leicawb::M240AwbResult r = leicawb::m240Auto(src, m240.profile, m240.awb, windows, scene, k, bvQ8, hsmRounds);
        if (r.gains[0] <= 0 || r.gains[2] <= 0) return false;
        white = m240.profile.whiteOfNeutral(r.neutral), x = r.x, y = r.y;
        return acceptSolvedPoint(model, key, white);
    }
    if (model == kM10r) {
        const M10rData &m10r = m10rData();
        if (!m10r.ok) return false;
        const double k = mastercolor::leicaExposure(key, mastercolor::kM10rBaselineEv);
        const leicawb::M10rAwbResult r = leicawb::m10rAuto(src, m10r.profile, m10r.fw, m10r.awb, windows, scene, k, bvQ8, hsmRounds);
        if (r.gains[0] <= 0 || r.gains[2] <= 0) return false;
        white = r.white, x = r.x, y = r.y;
        return acceptSolvedPoint(model, key, white);
    }
    return false;
}

}  // namespace

int leicaAwbModel(const std::string &look, const mastercolor::Params &params) {
    const auto wb = params.find("wb");
    if (wb == params.end() || std::lround(wb->second) != 2) return 0;
    if (look == "leica_m9") return kM9;
    if (look.rfind("leica_m240_", 0) == 0) return kM240;
    if (look.rfind("leica_m10r_", 0) == 0) return kM10r;
    return 0;
}

size_t leicaAwbPreviewWindows(int model) {
    return model == kM9 ? size_t(2 * kM9Windows) : model == kM240 ? size_t(kM240Windows) : model == kM10r ? size_t(kM10rWindows) : 0;
}

void leicaCaptureProProc(void *engine, const CaptureKernelArgs &builder, const size_t *offset, const size_t *global) {
    using namespace clapi;
    const Arg *args = builder.begin;
    static std::chrono::steady_clock::time_point lastLog{};
    const auto nowTp = std::chrono::steady_clock::now();
    const bool logNow = nowTp - lastLog > std::chrono::seconds(2);
    if (logNow) lastLog = nowTp;
    // The stock kernel's argument list differs between builds: 43 on the X9 Ultra, 30 on the X8 Ultra
    // (proproc_rgb_p010_u16_c1_buf). The head is the same on both; only the tail differs.
    struct Layout {
        size_t dst, firstRow, height;
        bool explicitScale;   // no scale / offset arguments: the output covers the whole source
    };
    const size_t count = size_t(builder.end - builder.begin);
    Layout layout{};
    if (count == 43) layout = {28, 29, 30, false};
    else if (count == 30) layout = {27, 28, 2, true};
    else {
        if (logNow) __android_log_print(ANDROID_LOG_INFO, "LeicaCapture", "proproc skipped: %zu arguments", count);
        return;
    }
    if (!global) return;
    // Once per frame: its first tile (or a new destination).
    void *dst = scalar<void *>(args[layout.dst]);
    const int firstRow = int(offset ? offset[1] : 0) + scalar<int>(args[layout.firstRow]);
    std::lock_guard<std::mutex> lock(mutex);
    if (dst == lastDst && firstRow != 0) return;
    lastDst = dst;
    std::string look;
    float toneWeight = 1, colourWeight = 1;
    mastercolor::Params params;
    if (!masterColorLook(look, toneWeight, colourWeight, params)) {
        if (logNow) __android_log_print(ANDROID_LOG_INFO, "LeicaCapture", "proproc: no custom look selected");
        return;
    }
    if (logNow)
        __android_log_print(ANDROID_LOG_INFO, "LeicaCapture", "proproc first tile: look=%s model=%d", look.c_str(),
                            leicaAwbModel(look, params));
    const auto start = std::chrono::steady_clock::now();

    Api api(engine);
    void *queue = field<void *>(engine, 0x50);
    Pass pass{};
    pass.at = std::chrono::steady_clock::now();
    if (!clOk(api.read(queue, scalar<void *>(args[17]), 1, 0, sizeof(float) * 9, pass.ccm.data(), 0, nullptr, nullptr), "leica read CCM")) return;
    // The gains ProProc applies to this source (redGain, 1, blueGain): the frame's white balance on the sensor RGB.
    pass.gain = {scalar<float>(args[12]), 1.0f, scalar<float>(args[13])};
    pass.ispGain = scalar<float>(args[15]);
    pass.luxIndex = scalar<int>(args[16]);
    pass.luxBlend = scalar<int>(args[16]) > 280;
    pass.model = leicaAwbModel(look, params);
    pass.width = int(global[0]), pass.height = scalar<int>(args[layout.height]);
    auto store = [&]() {
        if (passes.size() >= kPasses) passes.erase(passes.begin());
        passes.push_back(std::move(pass));
    };
    if (!pass.model) {
        store();
        return;
    }

    // The camera's windows of the source, sampled as ProProc samples it, on the output frame (ProProc's destination, sensor orientation).
    void *context = nullptr;
    if (programFailed || !clOk(api.queueInfo(queue, 0x1090, sizeof(context), &context, nullptr), "leica queue context")) {
        store();
        return;
    }
    auto &program = programs[context];
    if (programOrder.empty() || programOrder.back() != context) {
        bool known = false;
        for (void *key : programOrder) known = known || key == context;
        if (!known) programOrder.push_back(context);
        trim();
    }
    if (!program) {
        program = build(api, context, queue);
        if (!program) {
            programs.erase(context);
            programFailed = true;
            store();
            return;
        }
    }
    const int width = pass.width, height = pass.height;
    std::vector<int> lattice;
    int wy, wx, items;
    if (pass.model == kM9) {
        lattice.resize(19 + 29 + 29);
        leicawb::m9Lattice(height, width, lattice.data(), lattice.data() + 19, lattice.data() + 48, wy, wx);
        items = 2 * kM9Windows;
    } else if (pass.model == kM240) {
        lattice.resize(30 + 30);
        leicawb::m240Lattice(height, width, lattice.data(), lattice.data() + 30, wy, wx);
        items = kM240Windows;
    } else {
        lattice.resize(64 + 64);
        leicawb::m10rLattice(height, width, lattice.data(), lattice.data() + 64, wy, wx);
        items = kM10rWindows;
    }
    int error = 0;
    void *latticeMem = api.createBuffer(context, 4 | 32, lattice.size() * sizeof(int), lattice.data(), &error);   // read only | copy host pointer
    if (!clOk(error, "leica lattice buffer")) {
        store();
        return;
    }
    void *outMem = api.createBuffer(context, 1, size_t(items) * 4 * sizeof(float), nullptr, &error);   // read write
    if (!clOk(error, "leica out buffer")) {
        api.releaseMem(latticeMem);
        store();
        return;
    }
    const float maxValue = scalar<float>(args[20]);
    void *kernel = pass.model == kM9 ? program->m9 : pass.model == kM240 ? program->m240 : program->m10r;
    auto setInt = [&](unsigned i, int v) { return clOk(api.setArg(kernel, i, sizeof(v), &v), "leica arg"); };
    auto setFloat = [&](unsigned i, float v) { return clOk(api.setArg(kernel, i, sizeof(v), &v), "leica arg"); };
    // Where the output frame sits in the source: upstream passes the stock kernel's own scale and offset
    // arguments; the X8U kernel has none, and its output is the whole source.
    float scaleW = 1, scaleH = 1;
    int offX = 0, offY = 0;
    if (!layout.explicitScale) {
        scaleW = scalar<float>(args[24]), scaleH = scalar<float>(args[25]);
        offX = scalar<int>(args[26]), offY = scalar<int>(args[27]);
    }
    bool ok = clOk(api.setArg(kernel, 0, args[0].size, args[0].value), "leica src") && clOk(api.setArg(kernel, 1, args[1].size, args[1].value), "leica srcW") &&
              clOk(api.setArg(kernel, 2, args[2].size, args[2].value), "leica srcH") && clOk(api.setArg(kernel, 3, args[3].size, args[3].value), "leica stride") &&
              setFloat(4, scaleW) && setFloat(5, scaleH) && setInt(6, offX) && setInt(7, offY) &&
              setInt(8, width) && setInt(9, height) && setFloat(10, maxValue) && setInt(11, wy) && setInt(12, wx) &&
              clOk(api.setArg(kernel, 13, sizeof(latticeMem), &latticeMem), "leica lattice") && clOk(api.setArg(kernel, 14, sizeof(outMem), &outMem), "leica out");
    const size_t groups[1] = {size_t((items + 63) / 64 * 64)}, local[1] = {64};
    std::vector<float> means(size_t(items) * 4);
    ok = ok && clOk(api.enqueue(queue, kernel, 1, nullptr, groups, local, 0, nullptr, nullptr), "leica enqueue") &&
         clOk(api.read(queue, outMem, 1, 0, means.size() * sizeof(float), means.data(), 0, nullptr, nullptr), "leica read");
    api.releaseMem(latticeMem);
    api.releaseMem(outMem);
    if (ok) {
        pass.windows.resize(size_t(items) * 3);
        for (int w = 0; w < items; w++)
            for (int c = 0; c < 3; c++) pass.windows[size_t(3 * w + c)] = means[size_t(4 * w + c)];
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "ProProc pass %dx%d gain (%.4f, %.4f) isp %.3f: %s windows in %lld ms", width, height, pass.gain[0],
                        pass.gain[2], pass.ispGain, ok ? "sampled" : "FAILED to sample",
                        (long long)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start).count());
    store();
}

double aecFrameBv(const uint8_t *info, size_t size) {
    constexpr size_t kBvOffset = 0xac;   // camera.qcom.core reads it here for the EXIF BrightnessValue
    if (!info || size < kBvOffset + sizeof(float)) return NAN;
    float bv;
    std::memcpy(&bv, info + kBvOffset, sizeof bv);
    return std::isfinite(bv) ? double(bv) : NAN;
}

bool leicaCaptureFrame(const mastercolor::Key &frameKey, double bv, int width, int height, int luxIndex, bool hasPreviewPoint,
                       int previewX, int previewY, LeicaFrame &out) {
    out.ccm = frameKey.ccm;
    out.gain = frameKey.cameraGain;
    out.hasPoint = false;
    const int model = leicaAwbModel(frameKey.look, frameKey.params);

    Pass pass;
    bool havePass = false;
    {
        std::lock_guard<std::mutex> lock(mutex);
        const Pass *found = nullptr;
        double bestScore = 0;
        const auto now = std::chrono::steady_clock::now();
        const bool validFrameGain = frameKey.cameraGain[0] > 0 && frameKey.cameraGain[1] > 0 && frameKey.cameraGain[2] > 0;
        for (size_t i = passes.size(); i-- > 0;) {
            const Pass &candidate = passes[i];
            // ProProc works on its own intermediate size, while the final main image is always normalised to the
            // capture size. Their dimensions therefore cannot identify a frame. The model, AWB gains, CCM and
            // exposure level can: they change with the physical source and with every zoom/crop decision.
            if (candidate.model != model ||
                std::abs(candidate.luxIndex - luxIndex) > kLuxTolerance || now - candidate.at > kPassMaxAge || !validFrameGain)
                continue;
            bool ccmNear = true;
            for (int c = 0; c < 9 && ccmNear; c++)
                ccmNear = std::fabs(candidate.ccm[c] - frameKey.ccm[c]) <= kCcmStep * 1.01f;
            if (!ccmNear) continue;
            bool gainNear = true;
            for (int c = 0; c < 3 && gainNear; c++) {
                const float tolerance = std::max(kGainAbsTolerance, std::fabs(frameKey.cameraGain[c]) * kGainRelTolerance);
                gainNear = std::fabs(candidate.gain[c] - frameKey.cameraGain[c]) <= tolerance;
            }
            if (!gainNear) continue;
            double score = 0;
            for (int c = 0; c < 9; c++) score += std::fabs(candidate.ccm[c] - frameKey.ccm[c]) / kCcmStep;
            for (int c = 0; c < 3; c++) {
                const float tolerance = std::max(kGainAbsTolerance, std::fabs(frameKey.cameraGain[c]) * kGainRelTolerance);
                score += std::fabs(candidate.gain[c] - frameKey.cameraGain[c]) / tolerance;
            }
            score += double(std::abs(candidate.luxIndex - luxIndex)) / kLuxTolerance;
            if (candidate.luxBlend != frameKey.luxBlend) score += 0.25;
            // Walking backwards keeps the newest pass when two candidates score exactly the same.
            if (!found || score < bestScore) found = &candidate, bestScore = score;
        }
        if (found) pass = *found, havePass = true;
    }
    if (havePass) {
        out.ccm = pass.ccm;
        out.gain = pass.gain;
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "%s ProProc pass accepted for %dx%d lux %d: frame gain (%.4f, %.4f), pass %dx%d lux %d gain (%.4f, %.4f)",
                            modelName(model), width, height, luxIndex, frameKey.cameraGain[0], frameKey.cameraGain[2], pass.width,
                            pass.height, pass.luxIndex, pass.gain[0], pass.gain[2]);
    } else if (model) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "%s ProProc pass rejected for %dx%d lux %d: frame gain (%.4f, %.4f), using this frame's metadata and point",
                            modelName(model), width, height, luxIndex, frameKey.cameraGain[0], frameKey.cameraGain[2]);
    }
    if (!model) return true;

    // Exposure: ProProc's linear light is CCM * AWB * (source * ISP gain); the master engine puts the frame's 18 % grey at 0.18 through its
    // front stage, so the source times ispGain * 0.18 / greyY is the scene-referred sensor RGB of the dual-DCP bridge.
    mastercolor::Key key = frameKey;
    key.path = mastercolor::Path::Main;
    key.ccm = out.ccm;
    key.cameraGain = out.gain;
    if (havePass) key.luxBlend = pass.luxBlend;
    leicawb::Profile src;
    const bool haveLens = mastercolor::sceneLensProfile(key.lens, src);
    bool havePoint = false;
    double greyY = 0;
    if (havePass && !pass.windows.empty() && haveLens &&
        mastercolor::sceneGreyLuminance(key, greyY) && greyY > 0) {
        const double toScene = double(pass.ispGain) * 0.18 / greyY;
        std::vector<float> windows(pass.windows.size());
        for (size_t i = 0; i < windows.size(); i++) windows[i] = float(pass.windows[i] * toScene);
        {
            // Diagnostic: the windows as the solver gets them, and a coarse map of the R/G lattice.
            static std::chrono::steady_clock::time_point lastLog{};
            const auto nowTp = std::chrono::steady_clock::now();
            if (nowTp - lastLog > std::chrono::seconds(2)) {
                lastLog = nowTp;
                const size_t count = windows.size() / 3;
                double mean[3] = {0, 0, 0};
                for (size_t w = 0; w < count; w++)
                    for (int c = 0; c < 3; c++) mean[c] += windows[3 * w + size_t(c)];
                for (int c = 0; c < 3; c++) mean[c] /= double(count ? count : 1);
                __android_log_print(ANDROID_LOG_INFO, kTag, "windows=%zu mean=%.4f/%.4f/%.4f max=%.4f", count, mean[0], mean[1],
                                    mean[2], *std::max_element(windows.begin(), windows.end()));
                if (model == kM9) {
                    static const char *ramp = " .:-=+*#%@";
                    for (int row = 0; row < 19; row += 2) {
                        char line[32];
                        int at = 0;
                        for (int col = 0; col < 29; col += 2) {
                            const size_t w = size_t(row) * 58 + size_t(col);
                            const double lum = 0.299 * windows[3 * w] + 0.587 * windows[3 * w + 1] + 0.114 * windows[3 * w + 2];
                            int level = int(lum * 9.99);
                            line[at++] = ramp[level < 0 ? 0 : level > 9 ? 9 : level];
                        }
                        line[at] = 0;
                        __android_log_print(ANDROID_LOG_INFO, kTag, "cap map %s", line);
                    }
                }
            }
        }
        const auto start = std::chrono::steady_clock::now();
        leicawb::Vec3 white{};
        havePoint = solve(model, src, windows.data(), key, bv, false, out.gain, white, out.x, out.y);
        if (havePoint) {
            out.hasPoint = true;
            double cct, duv;
            leicawb::cctDuv(white, cct, duv);
            __android_log_print(ANDROID_LOG_INFO, kTag,
                                "%s AWB %dx%d lens=%s frame %dK gain (%.4f, %.4f) BV %.2f toScene %.3f -> plane (%d,%d) %.0fK Duv %+.4f, %lld ms",
                                modelName(model), pass.width, pass.height, key.lens.c_str(), key.cct, out.gain[0], out.gain[2], bv,
                                toScene, out.x, out.y, cct, duv,
                                (long long)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start).count());
        }
    }
    if (!havePoint) {
        if (hasPreviewPoint) {
            out.x = previewX, out.y = previewY, out.hasPoint = true;
            __android_log_print(ANDROID_LOG_INFO, kTag,
                                "%s preview point %dx%d lens=%s frame %dK gain (%.4f, %.4f) -> plane (%d,%d)",
                                modelName(model), width, height, key.lens.c_str(), key.cct, out.gain[0], out.gain[2], previewX,
                                previewY);
        } else {
            __android_log_print(ANDROID_LOG_INFO, kTag,
                                "%s frame white %dx%d lens=%s frame %dK gain (%.4f, %.4f): no firmware plane point",
                                modelName(model), width, height, key.lens.c_str(), key.cct, out.gain[0], out.gain[2]);
        }
    }
    return true;
}

bool leicaPreviewAwb(const mastercolor::Key &key, const float *samples, size_t count, double bv, int &outX, int &outY) {
    const int model = leicaAwbModel(key.look, key.params);
    const size_t windows = leicaAwbPreviewWindows(model);
    if (!samples || !windows || count < windows * 3 || key.cct < 1500 || key.cct > 20000) return false;
    leicawb::Profile src;
    if (!mastercolor::sceneLensProfile(key.lens, src)) return false;
    mastercolor::Key previewKey = key;
    previewKey.path = mastercolor::Path::Preview;
    double greyY = 0;
    if (!mastercolor::sceneGreyLuminance(previewKey, greyY) || !(greyY > 0.0)) return false;
    mastercolor::detail::Mat3 ccm;
    for (int i = 0; i < 9; i++) {
        if (!std::isfinite(key.ccm[i])) return false;
        ccm[i] = key.ccm[i];
    }
    const double det = ccm[0] * (ccm[4] * ccm[8] - ccm[5] * ccm[7]) -
                       ccm[1] * (ccm[3] * ccm[8] - ccm[5] * ccm[6]) +
                       ccm[2] * (ccm[3] * ccm[7] - ccm[4] * ccm[6]);
    if (std::fabs(det) < 1e-9) return false;
    // Preview codes -> white-balanced sensor RGB (inverse CCM) -> the sensor RGB itself, divided by the frame's AWB gains: the same
    // source the capture's AWB samples in ProProc.
    if (!(key.cameraGain[0] > 0 && key.cameraGain[1] > 0 && key.cameraGain[2] > 0)) return false;
    const mastercolor::detail::Mat3 invCcm = mastercolor::detail::inv(ccm);
    const leicawb::Vec3 ns = {1.0 / key.cameraGain[0], 1.0 / key.cameraGain[1], 1.0 / key.cameraGain[2]};
    const double scale = 0.18 / greyY;
    std::vector<float> cam(windows * 3);
    for (size_t w = 0; w < windows; w++) {
        const double code[3] = {samples[3 * w], samples[3 * w + 1], samples[3 * w + 2]};
        double lin[3];
        if (!mastercolor::decodePreviewCode(code, lin)) return false;
        const auto bal = mastercolor::detail::xform(invCcm, {lin[0], lin[1], lin[2]});
        for (int c = 0; c < 3; c++) cam[3 * w + size_t(c)] = float(std::max(bal[size_t(c)] * ns[size_t(c)] * scale, 0.0));
    }
    leicawb::Vec3 white{};
    const bool solved = solve(model, src, cam.data(), key, bv, true, key.cameraGain, white, outX, outY);
    {
        static std::chrono::steady_clock::time_point lastLog{};
        const auto nowTp = std::chrono::steady_clock::now();
        if (nowTp - lastLog > std::chrono::seconds(1)) {
            lastLog = nowTp;
            double cct = 0, duv = 0;
            leicawb::cctDuv(white, cct, duv);
            __android_log_print(ANDROID_LOG_INFO, kTag, "preview solve model=%d solved=%d point=(%d,%d) cct=%.0f frame=%dK", model,
                                solved ? 1 : 0, outX, outY, cct, key.cct);
        }
    }
    return solved;
}
