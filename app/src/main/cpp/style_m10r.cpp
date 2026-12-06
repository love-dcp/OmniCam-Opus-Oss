// Leica M10-R in-camera JPEG look (firmware 40.26.35.51, kind 17, looks/leica_m10r_<mode>.bin).
// The file layout and reference pipeline are documented in tools/mastercolor/m10r_engine.py.
#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>

#include "leica_frame.h"
#include "leica_wb.h"
#include "master_engine.h"
#include "master_style.h"

namespace mastercolor {
namespace {

using namespace detail;

// The firmware's CA9 AWB parameter block (m10r_awb.bin next to the engine), read once.
const leicawb::M10rAwb *m10rAwb() {
    static std::once_flag once;
    static leicawb::M10rAwb awb;
    static bool ok = false;
    std::call_once(once, [] {
        std::vector<uint8_t> blob;
        ok = readFile(engineDir() + "/m10r_awb.bin", blob) && awb.load(blob);
    });
    return ok ? &awb : nullptr;
}


constexpr size_t kToneLen = 10240;
constexpr size_t kDiffGammaLen = 32768;

struct M10rLook : Look {
    uint32_t satSteps = 0;            // 3 (color: low/medium/high) or 1 (monochrome: 0.0)
    float tLt = 0, tHt = 0;           // CA9 calibration temperatures (2850 K, 6807 K)
    Mat3 fm1{}, fm2{};                // Adobe Standard ForwardMatrix 1/2
    Mat3 cmLt{}, cmHt{};              // Firmware ColorMatrix_LT / HT (Q12 -> float)
    Mat3 xyzToPro{}, proToSrgb{};     // Firmware ProPhoto D50 <-> XYZ / linear sRGB
    Vec3 toneWeights{};               // TONE_CONTROL luminance weights [0.25, 0.6497, 0.1001]
    std::vector<uint16_t> tone;       // [3][10240], 32768 = 1.0
    std::vector<uint16_t> diffGamma;  // [32768], outputs [0..16383]
    Mat3 ycMatrix{}, ycInv{};         // BT.601 RGB <-> YCbCr
    std::vector<float> satScales;     // [satSteps]
    uint32_t hue = 0, sat = 0;
    float dcpT1 = 0, dcpT2 = 0;
    std::vector<float> hs1, hs2;      // M10-R Adobe Standard HueSatMap at dcpT1 / dcpT2
};

class M10rRenderer : public Renderer {
public:
    std::shared_ptr<const M10rLook> look;
    Mat3 cc0{}, srgbToP3{};
    LeicaSensor toM10r;               // sensor RGB -> 14-bit white-balanced M10-R raw (leica_frame.h)
    const uint16_t *tone = nullptr;   // chosen contrast step [10240]
    double satScale = 1.0;            // chosen saturation scale

    void render(const Vec3 &sensor, float out[3]) const override {
        Vec3 cam = toM10r(sensor);
        for (int i = 0; i < 3; ++i) cam[i] = std::max(cam[i], 0.0);

        // CC0: 14-bit WB camera RGB -> ProPhoto D50 linear [0..16383].
        Vec3 pro = xform(cc0, cam);
        for (int i = 0; i < 3; ++i) pro[i] = std::min(std::max(pro[i], 0.0), 16383.0);

        // TONE_CONTROL: isotropic RGB gain indexed by Y >> 1.
        const double y = std::min(std::max(
            look->toneWeights[0] * pro[0] + look->toneWeights[1] * pro[1] + look->toneWeights[2] * pro[2], 0.0), 16383.0);
        const int tIdx = std::min(std::max(int(std::floor(y * 0.5)), 0), int(kToneLen) - 1);
        const double gain = double(tone[tIdx]) / 32768.0;
        Vec3 proT{};
        for (int i = 0; i < 3; ++i) proT[i] = std::min(std::max(pro[i] * gain, 0.0), 16383.0);

        // CC1 (ProPhoto -> linear sRGB) -> 15-bit DIFF_GAMMA LUT -> normalized [0..1].
        const Vec3 lin = xform(look->proToSrgb, proT);
        Vec3 rgb{};
        for (int i = 0; i < 3; ++i) {
            const double v = std::min(std::max(lin[i], 0.0), double(kDiffGammaLen - 1));
            const int i0 = std::min(int(std::floor(v)), int(kDiffGammaLen) - 2);
            const double f = v - i0;
            const double g = look->diffGamma[i0] * (1.0 - f) + look->diffGamma[i0 + 1] * f;
            rgb[i] = g / 16383.0;
        }

        // BT.601 YCbCr + COLOR_DIF_SUPPRESSION.
        if (std::fabs(satScale - 1.0) > 1e-6) {
            Vec3 ycc = xform(look->ycMatrix, rgb);
            ycc[1] *= satScale;
            ycc[2] *= satScale;
            rgb = xform(look->ycInv, ycc);
        }
        for (int i = 0; i < 3; ++i) rgb[i] = std::min(std::max(rgb[i], 0.0), 1.0);
        style::clampToDisplay(xform(srgbToP3, {srgbDecode(rgb[0]), srgbDecode(rgb[1]), srgbDecode(rgb[2])}), out);
    }
};

class M10rStyle : public Style {
public:
    const char *id() const override { return "m10r"; }
    bool ownsKind(uint32_t kind) const override { return kind == 17; }

    std::shared_ptr<const Look> parse(uint32_t, const std::vector<uint8_t> &blob, size_t &at) const override {
        auto d = std::make_shared<M10rLook>();
        std::vector<float> tw;
        if (!readValue(blob, at, d->satSteps) || (d->satSteps != 1 && d->satSteps != 3) ||
            !readValue(blob, at, d->tLt) || !readValue(blob, at, d->tHt) ||
            !(d->tLt > 0 && d->tHt > 0 && d->tLt != d->tHt) ||
            !readMat(blob, at, d->fm1) || !readMat(blob, at, d->fm2) ||
            !readMat(blob, at, d->cmLt) || !readMat(blob, at, d->cmHt) ||
            !readMat(blob, at, d->xyzToPro) || !readMat(blob, at, d->proToSrgb) ||
            !readFloats(blob, at, 3, tw))
            return nullptr;
        d->toneWeights = {tw[0], tw[1], tw[2]};

        const size_t toneBytes = 3 * kToneLen * 2;
        const size_t dgBytes = kDiffGammaLen * 2;
        if (at + toneBytes + dgBytes > blob.size()) return nullptr;
        d->tone.resize(3 * kToneLen);
        std::memcpy(d->tone.data(), blob.data() + at, toneBytes);
        at += toneBytes;
        d->diffGamma.resize(kDiffGammaLen);
        std::memcpy(d->diffGamma.data(), blob.data() + at, dgBytes);
        at += dgBytes;

        if (!readMat(blob, at, d->ycMatrix) || !readFloats(blob, at, d->satSteps, d->satScales)) return nullptr;
        d->ycInv = inv(d->ycMatrix);

        const bool ok = readValue(blob, at, d->hue) && readValue(blob, at, d->sat) &&
                        d->hue >= 2 && d->hue <= 360 && d->sat >= 2 && d->sat <= 64 &&
                        readValue(blob, at, d->dcpT1) && readValue(blob, at, d->dcpT2) &&
                        d->dcpT1 > 0 && d->dcpT2 > 0 && d->dcpT1 != d->dcpT2 &&
                        readFloats(blob, at, size_t(d->hue) * d->sat * 3, d->hs1) &&
                        readFloats(blob, at, size_t(d->hue) * d->sat * 3, d->hs2);
        return ok ? d : nullptr;
    }

    bool sensorInput() const override { return true; }

    std::unique_ptr<Renderer> prepare(const std::shared_ptr<const Look> &file, const Key &key, const Vec3 &grey) const override {
        auto look = std::static_pointer_cast<const M10rLook>(file);
        auto renderer = std::make_unique<M10rRenderer>();
        leicawb::Profile src;
        leicawb::Vec3 neutral;
        if (!sceneLensProfile(key.lens, src) || !leicaFrameNeutral(key, neutral)) return nullptr;
        const leicawb::Profile adobe = leicaProfile(leicawb::kM10rCm1, leicawb::kM10rCm2, look->fm1, look->fm2, look->dcpT1, look->dcpT2,
                                                    int(look->hue), int(look->sat), look->hs1, look->hs2);
        // White balance: 0 the frame's own white; 1 M10-R firmware preset (wb_preset); 2 M10-R CA9 AWB (leica_capture.cpp /
        // preview); 3 M10-R firmware 63-step Kelvin (wb_kelvin). The bridge always takes the scene light (frame's white),
        // while the mode picks M10-R camera WB gain and dynamic CA9 CC0.
        leicawb::M10rFirmware fw;
        fw.cmLt = look->cmLt, fw.cmHt = look->cmHt, fw.xyzToPro = look->xyzToPro, fw.tLt = look->tLt, fw.tHt = look->tHt;
        const int wb = int(std::lround(style::param(key, "wb", 0.0f, 0.0f, 3.0f)));
        leicawb::M10rResult wbRes;
        if (wb == 1 || wb == 3) {
            const leicawb::M10rAwb *awb = m10rAwb();
            if (!awb) return nullptr;
            wbRes = wb == 1
                ? leicawb::m10rPreset(src, fw, *awb, neutral, int(std::lround(style::param(key, "wb_preset", 0.0f, 0.0f, 6.0f))))
                : leicawb::m10rKelvin(src, fw, *awb, neutral, style::param(key, "wb_kelvin", 5200.0f, 2000.0f, 13100.0f));
            if (!(wbRes.gain[0] > 0 && wbRes.gain[2] > 0)) return nullptr;
        } else {
            wbRes = leicawb::m10rWb(src, adobe, fw, neutral);
            int x = 0, y = 0;
            if (wb == 2 && leicaAwbPoint(key, x, y)) {
                const leicawb::M10rAwb *awb = m10rAwb();
                if (!awb) return nullptr;
                wbRes = leicawb::m10rGainAtPoint(src, fw, *awb, neutral, x, y);
                if (!(wbRes.gain[0] > 0 && wbRes.gain[2] > 0)) return nullptr;
            }
        }
        renderer->cc0 = wbRes.cc0;
        // The M10-R's exposure (AnyCam): its raw in 14-bit codes of the white level 15000.
        if (!renderer->toM10r.prepare(key, grey, adobe, wbRes.whiteScene, wbRes.gain, leicaExposure(key, kM10rBaselineEv) * 15000.0)) return nullptr;
        renderer->srgbToP3 = mul(inv(kP3ToXyz), kSrgbToXyz);

        const int contrast = std::min(std::max(int(std::lround(style::param(key, "contrast", 0.0f, -1.0f, 1.0f))), -1), 1) + 1;
        const int saturation = (look->satSteps == 3)
            ? std::min(std::max(int(std::lround(style::param(key, "saturation", 0.0f, -1.0f, 1.0f))), -1), 1) + 1
            : 0;
        renderer->tone = look->tone.data() + size_t(contrast) * kToneLen;
        renderer->satScale = double(look->satScales[saturation]);
        renderer->look = look;
        return renderer;
    }
};

}  // namespace

const Style &m10rStyle() {
    static const M10rStyle style;
    return style;
}

}  // namespace mastercolor
