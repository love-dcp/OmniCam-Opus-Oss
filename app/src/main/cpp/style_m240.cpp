// Leica M (Typ 240) film modes Standard, Vivid and Smooth (kind 16, looks/leica_m240_<mode>.bin). The file layout and the tables'
// meaning are described in tools/mastercolor/m240_engine.py, which is the reference.
#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>

#include <mutex>

#include "leica_frame.h"
#include "leica_shoulder.h"
#include "leica_wb.h"
#include "master_engine.h"
#include "master_style.h"

namespace mastercolor {
namespace {

using namespace detail;

// The firmware's AWB parameter block (m240_awb.bin next to the engine), read once.
const leicawb::M240Awb *m240Awb() {
    static std::once_flag once;
    static leicawb::M240Awb awb;
    static bool ok = false;
    std::call_once(once, [] {
        std::vector<uint8_t> blob;
        ok = readFile(engineDir() + "/m240_awb.bin", blob) && awb.load(blob);
    });
    return ok ? &awb : nullptr;
}

struct M240Look : Look {
    uint32_t steps = 0;               // 5 (Standard: the menu's contrast and saturation steps) or 1 (Vivid, Smooth)
    Mat3 fm1{}, fm2{}, colorcomp{};   // Adobe Standard ForwardMatrix1/2 and firmware sRGB colorcomp (group 1)
    std::vector<uint16_t> tone;       // [steps][4096], 2048 = 1.0
    std::vector<uint8_t> gamma;       // [4096]
    std::vector<uint8_t> lumisat;     // [steps][256], 128 = 1.0
    uint32_t hue = 0, sat = 0;
    float t1 = 0, t2 = 0;
    std::vector<float> hs1, hs2;      // the M240 Adobe Standard HueSatMap at t1 / t2
};

// Setting "enhance": 0 the firmware's clips, 1 soft shoulder (highlights and the colours the saturation step pushes out of sRGB), 2 wider
// gamut (those colours go to Display P3 as they are).
enum Enhance { kOff = 0, kSoft = 1, kGamut = 2 };

// How far the colour is from its luma towards the sRGB limits: 1 = on the limit.
double gamutReach(const Vec3 &rgb, double luma) {
    double reach = 0;
    for (double c : rgb) {
        const double d = c - luma, room = d > 0 ? 1.0 - luma : luma;
        if (d != 0) reach = std::max(reach, std::fabs(d) / std::max(room, 1e-6));
    }
    return reach;
}

class M240Renderer : public Renderer {
public:
    std::shared_ptr<const M240Look> look;
    Mat3 srgbToP3{};
    LeicaSensor toM240;                  // sensor RGB -> white-balanced M240 raw in 12-bit codes (leica_frame.h)
    const uint16_t *tone = nullptr;      // the chosen contrast step
    const uint8_t *lumisat = nullptr;    // the chosen saturation step
    int enhance = kOff;
    std::unique_ptr<LeicaHighlight> highlight;   // soft shoulder

    void render(const Vec3 &sensor, float out[3]) const override {
        Vec3 cam = toM240(sensor);
        for (int i = 0; i < 3; ++i) cam[i] = std::min(std::max(cam[i], 0.0), highlight ? 1e9 : 4095.0);
        // G: firmware sRGB colorcomp matrix -> tone gain on each channel -> gamma curve -> BT.601 chroma gain by luma.
        const Vec3 lin = xform(look->colorcomp, cam);
        Vec3 enc{};
        for (int i = 0; i < 3; ++i) {
            if (highlight && lin[i] > highlight->knee()) {
                enc[i] = highlight->soft(lin[i]);
                continue;
            }
            const int code = int(std::floor(std::min(std::max(lin[i], 0.0), 4095.0)));
            const int y = int(std::floor(std::min(double(code) * tone[code] / 2048.0, 4095.0)));
            enc[i] = look->gamma[y] / 255.0;
        }
        const double luma = 0.299 * enc[0] + 0.587 * enc[1] + 0.114 * enc[2];
        const double s = lumisat[std::min(std::max(int(std::floor(luma * 255.0)), 0), 255)] / 128.0;
        const double cb = (enc[2] - luma) * 0.564 * s, cr = (enc[0] - luma) * 0.713 * s;
        const double r = luma + 1.402 * cr, b = luma + 1.772 * cb;
        const double g = (luma - 0.299 * r - 0.114 * b) / 0.587;
        if (enhance == kSoft) {
            // The saturation step's push beyond the limit is folded into the room the colour had before it; a colour it leaves well
            // inside, and every colour at gain 1 or less, stays as it is. Luma and hue are kept.
            const Vec3 pushed = {r, g, b};
            const double before = std::min(gamutReach(enc, luma), 1.0), reach = gamutReach(pushed, luma), start = std::max(before, 0.8);
            double keep = 1.0;
            if (reach > start) {
                const double u = reach - start, room = 1.0 - start;
                keep = (start + (room > 0 ? room * u / (room + u) : 0.0)) / reach;
            }
            Vec3 p3{};
            for (int i = 0; i < 3; ++i) p3[i] = srgbDecode(std::min(std::max(luma + (pushed[i] - luma) * keep, 0.0), 1.0));
            style::clampToDisplay(xform(srgbToP3, p3), out);
            return;
        }
        if (enhance == kGamut) {
            auto decode = [](double e) { return e < 0 ? -srgbDecode(-e) : srgbDecode(e); };
            style::clampToDisplay(pullToP3Gamut(xform(srgbToP3, {decode(r), decode(g), decode(b)})), out);
            return;
        }
        const Vec3 clipped = {std::min(std::max(r, 0.0), 1.0), std::min(std::max(g, 0.0), 1.0), std::min(std::max(b, 0.0), 1.0)};
        style::clampToDisplay(xform(srgbToP3, {srgbDecode(clipped[0]), srgbDecode(clipped[1]), srgbDecode(clipped[2])}), out);
    }
};

class M240Style : public Style {
public:
    const char *id() const override { return "m240"; }
    bool ownsKind(uint32_t kind) const override { return kind == 16; }

    std::shared_ptr<const Look> parse(uint32_t, const std::vector<uint8_t> &blob, size_t &at) const override {
        auto d = std::make_shared<M240Look>();
        if (!readValue(blob, at, d->steps) || (d->steps != 1 && d->steps != 5) ||
            !readMat(blob, at, d->fm1) || !readMat(blob, at, d->fm2) || !readMat(blob, at, d->colorcomp))
            return nullptr;
        const size_t toneBytes = size_t(d->steps) * 4096 * 2, lumiBytes = size_t(d->steps) * 256;
        if (at + toneBytes + 4096 + lumiBytes > blob.size()) return nullptr;
        d->tone.resize(size_t(d->steps) * 4096);
        std::memcpy(d->tone.data(), blob.data() + at, toneBytes);
        at += toneBytes;
        d->gamma.assign(blob.begin() + at, blob.begin() + at + 4096);
        at += 4096;
        d->lumisat.assign(blob.begin() + at, blob.begin() + at + lumiBytes);
        at += lumiBytes;
        const bool ok = readValue(blob, at, d->hue) && readValue(blob, at, d->sat) && d->hue >= 2 && d->hue <= 360 && d->sat >= 2 && d->sat <= 64 &&
                        readValue(blob, at, d->t1) && readValue(blob, at, d->t2) && d->t1 > 0 && d->t2 > 0 && d->t1 != d->t2 &&
                        readFloats(blob, at, size_t(d->hue) * d->sat * 3, d->hs1) && readFloats(blob, at, size_t(d->hue) * d->sat * 3, d->hs2);
        return ok ? d : nullptr;
    }

    bool sensorInput() const override { return true; }

    std::unique_ptr<Renderer> prepare(const std::shared_ptr<const Look> &file, const Key &key, const Vec3 &grey) const override {
        auto look = std::static_pointer_cast<const M240Look>(file);
        auto renderer = std::make_unique<M240Renderer>();
        leicawb::Profile src;
        if (!sceneLensProfile(key.lens, src)) return nullptr;
        const leicawb::Profile m240 = leicaProfile(leicawb::kM240Cm1, leicawb::kM240Cm2, look->fm1, look->fm2, look->t1, look->t2,
                                                   int(look->hue), int(look->sat), look->hs1, look->hs2);
        // White balance: 0 the frame's own white; 1 M240 firmware preset (wb_preset); 2 M240 AWB (leica_capture.cpp /
        // preview); 3 M240 firmware 63-step Kelvin (wb_kelvin). The bridge always takes the scene light, the frame's own white;
        // the mode only chooses the M240 gain.
        leicawb::Vec3 neutral;
        if (!leicaFrameNeutral(key, neutral)) return nullptr;
        const int wb = int(std::lround(style::param(key, "wb", 0.0f, 0.0f, 3.0f)));
        leicawb::M240Result frame;
        if (wb == 1 || wb == 3) {
            const leicawb::M240Awb *awb = m240Awb();
            if (!awb) return nullptr;
            frame = wb == 1
                ? leicawb::m240Preset(src, *awb, neutral, int(std::lround(style::param(key, "wb_preset", 0.0f, 0.0f, 7.0f))))
                : leicawb::m240Kelvin(src, *awb, neutral, style::param(key, "wb_kelvin", 5200.0f, 2000.0f, 13100.0f));
            if (!(frame.gain[0] > 0 && frame.gain[2] > 0)) return nullptr;
        } else {
            frame = leicawb::m240Wb(src, m240, neutral);
            int x = 0, y = 0;
            if (wb == 2 && leicaAwbPoint(key, x, y)) {
                const leicawb::M240Awb *awb = m240Awb();
                if (!awb) return nullptr;
                int g[3];
                awb->gainsAt(x, y, g);
                if (g[0] <= 0 || g[2] <= 0) return nullptr;
                frame.gain = {g[0] / 256.0, 1.0, g[2] / 256.0};
            }
        }
        const leicawb::Vec3 white = frame.whiteScene;
        const leicawb::Vec3 gain = frame.gain;
        // The M240's exposure (AnyCam): its raw in 12-bit codes, the 14-bit white level 15000 shifted into the colorcomp scale.
        if (!renderer->toM240.prepare(key, grey, m240, white, gain, leicaExposure(key, kM240BaselineEv) * (15000.0 / 4.0))) return nullptr;
        renderer->srgbToP3 = mul(inv(kP3ToXyz), kSrgbToXyz);
        // Standard: the menu's five steps, low .. high, stored -2 .. 2 (0 = the middle). Vivid and Smooth have one fixed step.
        int contrast = 0, saturation = 0;
        if (look->steps == 5) {
            contrast = std::min(std::max(int(std::lround(style::param(key, "contrast", 0.0f, -2.0f, 2.0f))), -2), 2) + 2;
            saturation = std::min(std::max(int(std::lround(style::param(key, "saturation", 0.0f, -2.0f, 2.0f))), -2), 2) + 2;
        }
        renderer->tone = look->tone.data() + size_t(contrast) * 4096;
        renderer->lumisat = look->lumisat.data() + size_t(saturation) * 256;
        renderer->enhance = int(std::lround(style::param(key, "enhance", 0.0f, 0.0f, 2.0f)));
        if (renderer->enhance == kSoft) {
            std::vector<double> encoded(4096);
            for (int x = 0; x < 4096; ++x)
                encoded[size_t(x)] = look->gamma[size_t(std::min(double(x) * renderer->tone[x] / 2048.0, 4095.0))] / 255.0;
            // The phone's sensor clip of a neutral, as a 12-bit code.
            const double clip = 0.18 * leicaExposure(key, kM240BaselineEv) * sensorHeadroom() * (15000.0 / 4.0);
            renderer->highlight = std::make_unique<LeicaHighlight>(std::move(encoded), clip);
        }
        renderer->look = look;
        return renderer;
    }
};

}  // namespace

const Style &m240Style() {
    static const M240Style style;
    return style;
}

}  // namespace mastercolor
