// Leica M9 (firmware 1.216) colour engine (kind 10, looks/leica_m9.bin). The file layout and the colour kernel are described in
// tools/mastercolor/m9_engine.py, which is the reference.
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

// The firmware's AWB parameter block (m9_awb_p3.bin next to the engine), read once.
const leicawb::M9Awb *m9Awb() {
    static std::once_flag once;
    static leicawb::M9Awb awb;
    static bool ok = false;
    std::call_once(once, [] {
        std::vector<uint8_t> blob;
        ok = readFile(engineDir() + "/m9_awb_p3.bin", blob) && awb.load(blob);
    });
    return ok ? &awb : nullptr;
}

struct M9Look : Look {
    Mat3 fm1{}, fm2{};              // Adobe Standard forward matrices at t1 / t2: XYZ D50 = FM * white-balanced camera
    std::vector<int32_t> records;   // [saturation 5][A, D65][3x3], 1.0 = 8192
    std::vector<uint8_t> curves;    // [contrast 5][2048], sRGB encoded
    std::vector<int32_t> mono;      // monochrome: [3x3], every row the luminance of the white-balanced camera RGB
    std::vector<uint8_t> monoCurves;   // monochrome [contrast 5][2048]
    uint32_t hue = 0, sat = 0;
    float t1 = 0, t2 = 0;
    std::vector<float> hs1, hs2;    // the M9 Adobe Standard HueSatMap at t1 / t2
};

// Setting "enhance": 0 the firmware's clip, 1 soft shoulder, 2 extended dynamic range (captures; the preview shows the SDR base, which is
// the firmware's own picture).
enum Enhance { kOff = 0, kSoft = 1, kRange = 2 };
int enhanceOf(const Key &key) { return int(std::lround(style::param(key, "enhance", 0.0f, 0.0f, 2.0f))); }

// The chosen contrast step of the colour or the B&W curves.
const uint8_t *curveOf(const M9Look &look, const Key &key) {
    const int contrast = std::min(std::max(int(std::lround(style::param(key, "contrast", 0.0f, -2.0f, 2.0f))), -2), 2) + 2;
    return (style::param(key, "mono", 0.0f, 0.0f, 1.0f) >= 0.5f ? look.monoCurves : look.curves).data() + contrast * 2048;
}

LeicaHighlight highlightOf(const uint8_t *curve, double sensorClip) {
    std::vector<double> encoded(2048);
    for (size_t i = 0; i < encoded.size(); ++i) encoded[i] = curve[i] / 255.0;
    return LeicaHighlight(std::move(encoded), sensorClip);
}

// The master's light at HLG code 1.0: the sensor clip of a neutral, and room for the coloured channels over it.
double masterPeak(const LeicaHighlight &h) { return 1.25 * h.kneeLight() * std::exp(LeicaHighlight::kMasterSlope * h.range()); }

// The phone's sensor clip of a neutral, as a tone index.
double sensorClip(const Key &key, double indexScale) {
    return 0.18 * leicaExposure(key, kM9BaselineEv) * sensorHeadroom() * 16383.0 * 8192.0 * indexScale;
}
constexpr double kColourIndex = 1.0 / 65536.0, kMonoIndex = 1.0 / 32768.0;   // monochrome: one stop more signal (m9_engine.py)
double indexScaleOf(const Key &key) { return style::param(key, "mono", 0.0f, 0.0f, 1.0f) >= 0.5f ? kMonoIndex : kColourIndex; }

// SDR: the firmware's picture, found back channel by channel (the extension is per sRGB channel).
// HDR: the brightness HDRTransform gives the firmware's picture without the enhancement, up to the knee. There the stock picture runs to
// its peak (1000 / 203 of SDR white) with the firmware's clip; here the same slope bends so that the peak is reached at the sensor clip.
// Hue and saturation are the master's.
class M9Tail : public HdrTail {
public:
    explicit M9Tail(LeicaHighlight h)
        : highlight_(std::move(h)), toSrgb_(mul(inv(kSrgbToXyz), kP3ToXyz)), toP3_(mul(inv(kP3ToXyz), kSrgbToXyz)), peak_(masterPeak(highlight_)) {
        const double knee = highlight_.kneeLight(), at = stockHdr(srgbEncodeLin(knee));
        const double lift = (std::log(stockHdr(srgbEncodeLin(knee * 1.06))) - std::log(stockHdr(srgbEncodeLin(knee * 0.94)))) / std::log(1.06 / 0.94);
        const double slope = lift * highlight_.slope(), room = std::log(kStockPeak / at), reach = slope * highlight_.range();
        const double bend = reach > room ? 1.0 / (1.0 / room - 1.0 / reach) : 0.0;
        gain_.resize(kSteps + 1);
        encodedPeak_ = encode(peak_);
        for (int i = 0; i <= kSteps; ++i) {
            const double light = srgbDecode(encodedPeak_ * std::max(i, 1) / kSteps);
            double hdr;
            if (light <= knee) {
                hdr = stockHdr(srgbEncodeLin(light));
            } else {
                const double u = slope * std::log(light / knee) / LeicaHighlight::kMasterSlope;
                hdr = std::min(at * std::exp(bend > 0 ? u / (1.0 + u / bend) : u), kStockPeak);
            }
            gain_[size_t(i)] = float(hdr / light);
        }
    }

    double peak() const override { return peak_; }

    void split(const Vec3 &master, Vec3 &sdr, Vec3 &hdr) const override {
        const double x = std::min((0.299 * encode(master[0]) + 0.587 * encode(master[1]) + 0.114 * encode(master[2])) / encodedPeak_, 1.0) * kSteps;
        const int i = std::min(int(x), kSteps - 1);
        const double gain = gain_[size_t(i)] + (gain_[size_t(i) + 1] - gain_[size_t(i)]) * (x - i);
        for (int c = 0; c < 3; ++c) hdr[c] = master[c] * gain;
        Vec3 rgb = xform(toSrgb_, master);
        for (double &c : rgb) c = highlight_.firmware(std::max(c, 0.0));
        sdr = xform(toP3_, rgb);
        for (double &c : sdr) c = std::min(std::max(c, 0.0), 1.0);
    }

private:
    static constexpr double kStockPeak = 1000.0 / 203.0;
    static constexpr int kSteps = 4096;

    static double encode(double x) { return x <= 0.0031308 ? 12.92 * std::max(x, 0.0) : 1.055 * std::pow(x, 1.0 / 2.4) - 0.055; }

    // HDRTransform's HDR light of the neutral it shows as `encoded` in SDR: its tone curve inverted, HLG with the 1.2 system gamma.
    static double stockHdr(double encoded) {
        const std::vector<float> &tone = engineData().toneCurve;
        size_t i = 1;
        while (i + 1 < tone.size() && tone[i] < encoded) ++i;
        const double step = tone[i] - tone[i - 1];
        const double code = double(i) - 1.0 + (step > 0 ? std::min(std::max((encoded - tone[i - 1]) / step, 0.0), 1.0) : 1.0);
        return std::pow(hlgInv(code / double(tone.size() - 1)), 1.2) * kStockPeak;
    }

    LeicaHighlight highlight_;
    Mat3 toSrgb_, toP3_;
    double peak_, encodedPeak_ = 1;
    std::vector<float> gain_;
};

class M9Renderer : public Renderer {
public:
    std::shared_ptr<const M9Look> look;
    Mat3 srgbToP3{};
    LeicaSensor toM9;                   // sensor RGB -> white-balanced M9 raw in [0, 1] of 14 bits (leica_frame.h)
    const int32_t *records = nullptr;   // the chosen saturation step: [A, D65][3x3]; monochrome: the same matrix twice
    int pairStride = 9;                 // 0 for monochrome
    double indexScale = kColourIndex;
    const uint8_t *curve = nullptr;     // the chosen contrast step
    std::unique_ptr<LeicaHighlight> highlight;   // with an enhancement
    bool soft = false;
    double peak = 1;                    // of the HDR master

    // The kernel without its clips: tone index of each channel, not limited to the table.
    Vec3 toneIndex(const Vec3 &sensor) const {
        Vec3 px = toM9(sensor), index{};
        for (double &c : px) c = std::floor(std::max(c, 0.0) * 16383.0);
        const int32_t *m = records + (px[0] >= px[1] ? 0 : pairStride);
        for (int i = 0; i < 3; ++i)
            index[i] = std::max(std::floor((m[i * 3] * px[0] + m[i * 3 + 1] * px[1] + m[i * 3 + 2] * px[2]) * indexScale), 0.0);
        return index;
    }

    bool renderHdr(const Vec3 &sensor, float out[3]) const override {
        Vec3 light = toneIndex(sensor);
        for (double &x : light) x = std::min(x <= highlight->knee() ? srgbDecode(curve[int(x)] / 255.0) : highlight->extended(x), peak);
        light = xform(srgbToP3, light);
        for (int c = 0; c < 3; ++c) out[c] = float(hlgOetf(light[c] / peak));
        return true;
    }

    void render(const Vec3 &sensor, float out[3]) const override {
        if (soft) {
            Vec3 light = toneIndex(sensor);
            for (double &x : light) x = srgbDecode(x <= highlight->knee() ? curve[int(x)] / 255.0 : highlight->soft(x));
            style::clampToDisplay(xform(srgbToP3, light), out);
            return;
        }
        const Vec3 cam = toM9(sensor);
        int px[3];
        for (int i = 0; i < 3; ++i) px[i] = int(std::floor(std::min(std::max(cam[i], 0.0), 1.0) * 16383.0));
        // G: the firmware kernel. R >= G takes the illuminant-A matrix, otherwise the D65 one.
        const int32_t *m = records + (px[0] >= px[1] ? 0 : pairStride);
        Vec3 encoded{};
        for (int i = 0; i < 3; ++i) {
            int32_t value = 0;
            for (int j = 0; j < 3; ++j) value += m[i * 3 + j] * px[j];
            // Floor division matches the DSP's signed high word on every host compiler.
            const int index = std::min(std::max(int(std::floor(value * indexScale)), 0), 2047);
            encoded[i] = curve[index] / 255.0;
        }
        style::clampToDisplay(xform(srgbToP3, {srgbDecode(encoded[0]), srgbDecode(encoded[1]), srgbDecode(encoded[2])}), out);
    }
};

class M9Style : public Style {
public:
    const char *id() const override { return "m9"; }
    bool ownsKind(uint32_t kind) const override { return kind == 10; }

    std::shared_ptr<const Look> parse(uint32_t, const std::vector<uint8_t> &blob, size_t &at) const override {
        auto d = std::make_shared<M9Look>();
        constexpr size_t kCurveBytes = 5 * 2048;
        bool ok = readMat(blob, at, d->fm1) && readMat(blob, at, d->fm2) &&
                  readInts(blob, at, 5 * 2 * 9, d->records) && at + kCurveBytes <= blob.size();
        if (!ok) return nullptr;
        d->curves.assign(blob.begin() + at, blob.begin() + at + kCurveBytes);
        at += kCurveBytes;
        if (!readInts(blob, at, 9, d->mono) || at + kCurveBytes > blob.size()) return nullptr;
        d->monoCurves.assign(blob.begin() + at, blob.begin() + at + kCurveBytes);
        at += kCurveBytes;
        ok = readValue(blob, at, d->hue) && readValue(blob, at, d->sat) && d->hue >= 2 && d->hue <= 360 && d->sat >= 2 && d->sat <= 64 &&
             readValue(blob, at, d->t1) && readValue(blob, at, d->t2) && d->t1 > 0 && d->t2 > 0 && d->t1 != d->t2 &&
             readFloats(blob, at, size_t(d->hue) * d->sat * 3, d->hs1) && readFloats(blob, at, size_t(d->hue) * d->sat * 3, d->hs2);
        return ok ? d : nullptr;
    }

    bool sensorInput() const override { return true; }

    std::shared_ptr<const HdrTail> hdrTail(const std::shared_ptr<const Look> &file, const Key &key) const override {
        if (!file || enhanceOf(key) != kRange) return nullptr;
        return std::make_shared<M9Tail>(highlightOf(curveOf(static_cast<const M9Look &>(*file), key), sensorClip(key, indexScaleOf(key))));
    }

    std::unique_ptr<Renderer> prepare(const std::shared_ptr<const Look> &file, const Key &key, const Vec3 &grey) const override {
        auto look = std::static_pointer_cast<const M9Look>(file);
        auto renderer = std::make_unique<M9Renderer>();
        const leicawb::M9Awb *awb = m9Awb();
        leicawb::Profile src;
        if (!awb || !sceneLensProfile(key.lens, src)) return nullptr;
        const leicawb::Profile m9 = leicaProfile(leicawb::kM9Cm1, leicawb::kM9Cm2, look->fm1, look->fm2, look->t1, look->t2, int(look->hue),
                                                 int(look->sat), look->hs1, look->hs2);
        // White balance: 0 the frame's own white; 1 M9 firmware preset (wb_preset); 2 M9 AWB (leica_capture.cpp /
        // leica_preview_gl.cpp); 3 M9 firmware 63-step Kelvin (wb_kelvin). The bridge always takes the scene light; the mode
        // only chooses the M9 gain.
        const int wb = int(std::lround(style::param(key, "wb", 0.0f, 0.0f, 3.0f)));
        leicawb::Vec3 neutral;
        if (!leicaFrameNeutral(key, neutral)) return nullptr;
        leicawb::M9Result white;
        if (wb == 1) {
            const int preset = int(std::lround(style::param(key, "wb_preset", 0.0f, 0.0f, 6.0f)));
            white = leicawb::m9Preset(src, *awb, neutral, preset);
        } else if (wb == 3) {
            const double kelvin = style::param(key, "wb_kelvin", 5200.0f, 2000.0f, 13100.0f);
            white = leicawb::m9Kelvin(src, *awb, neutral, kelvin);
        } else {
            white = leicawb::m9Camera(src, m9, *awb, neutral);
            int x = 0, y = 0;
            if (wb == 2 && leicaAwbPoint(key, x, y)) white.gain = awb->gainAt(x, y);
        }
        // The M9's exposure (AnyCam): its raw in [0, 1] of 14 bits.
        if (!renderer->toM9.prepare(key, grey, m9, white.white, white.gain, leicaExposure(key, kM9BaselineEv))) return nullptr;
        renderer->srgbToP3 = mul(inv(kP3ToXyz), kSrgbToXyz);
        // Contrast and saturation: the menu's five steps, low .. high, stored -2 .. 2 (0 = the middle). Monochrome (the menu's B&W)
        // has its own luminance matrix and five tone curves and no saturation steps.
        const int saturation = std::min(std::max(int(std::lround(style::param(key, "saturation", 0.0f, -2.0f, 2.0f))), -2), 2) + 2;
        if (style::param(key, "mono", 0.0f, 0.0f, 1.0f) >= 0.5f) {
            renderer->records = look->mono.data();
            renderer->pairStride = 0;
        } else {
            renderer->records = look->records.data() + saturation * 18;
        }
        renderer->indexScale = indexScaleOf(key);
        renderer->curve = curveOf(*look, key);
        if (const int enhance = enhanceOf(key)) {
            renderer->highlight = std::make_unique<LeicaHighlight>(highlightOf(renderer->curve, sensorClip(key, renderer->indexScale)));
            renderer->peak = masterPeak(*renderer->highlight);
            renderer->soft = enhance == kSoft;
        }
        renderer->look = look;
        return renderer;
    }
};

}  // namespace

const Style &m9Style() {
    static const M9Style style;
    return style;
}

}  // namespace mastercolor
