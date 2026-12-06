// LOG: the scene encoded into a camera maker's log, then the maker's own LUTs (looks/log_*.bin, kind 20;
// tools/mastercolor/log_engine.py). ARRI LogC3 (EI 800, AWG3) and LogC4 (AWG4), Apple Log (Rec.2020) and Apple Log 2
// (Apple Wide Gamut), DJI D-Log (D-Gamut): the curves and gamuts as their makers publish them.
//   type 0 file, a base: the encoding, ProPhoto D50 -> log gamut and the maker's display LUT (log -> Rec.709, BT.1886);
//                        without one (Apple Log 2, which Apple publishes none for) the log code itself is shown as that signal.
//   type 1 file, a look: a base name and a log -> log LUT (ARRI Look Library), applied before the display LUT.
// Setting user_lut = n (> 0) takes the user's LUT files/jiege/mastercolor/user/log_lut_<n> (MasterColor copies it from the
// settings app; LogLutStore.java writes it): "MCLOGUSR", u32 version 1, u32 mode (0 log -> Rec.709, replacing the display
// LUT; 1 log -> log, before it), cube. A cube is u32 n, u16[n^3 * 3] (/ 65535), red fastest.
// Exposure: the frame's 18 % grey at 0.18, the scene convention of every one of these curves.
// Setting native = 1 (原生) shows the maker's LUT as published; otherwise (适配, the default) the exposure is shifted so the
// 18 % grey lands at sRGB 118 like every other style, the makers' reference LUTs sitting it about 0.7 stop lower.
// Output is SDR only: the master HDR model's SDR picture is its toneCurve of the HLG code, so the output stage's inversion
// (invertOutput) is what keeps the SDR picture the maker's rendering; HDR comes from that model like every other style.
#include <cmath>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>

#include "master_engine.h"
#include "master_style.h"

namespace mastercolor {
namespace {

using namespace detail;

enum Encoding : uint32_t { kLogC3 = 0, kLogC4 = 1, kAppleLog = 2, kDLog = 3 };

struct Cube {
    int n = 0;
    std::vector<float> t;
    Vec3 at(const Vec3 &v) const { return cube(t, n, v); }
};

bool readCube(const std::vector<uint8_t> &blob, size_t &at, Cube &c) {
    uint32_t n = 0;
    if (!readValue(blob, at, n) || n < 2 || n > 129) return false;
    c.n = int(n);
    return readUnorm16(blob, at, size_t(n) * n * n * 3, c.t);
}

struct LogBase {
    uint32_t encoding = 0;
    Mat3 toLog{};
    bool hasSdr = false;
    Cube sdr;
};

struct LogLook : Look {
    std::shared_ptr<const LogBase> base;  // type 0
    std::string baseName;                 // type 1
    Cube look;                            // type 1
};

std::shared_ptr<LogBase> parseBase(const std::vector<uint8_t> &blob, size_t &at) {
    auto b = std::make_shared<LogBase>();
    uint32_t hasSdr = 0;
    if (!readValue(blob, at, b->encoding) || b->encoding > kDLog || !readMat(blob, at, b->toLog) ||
        !readValue(blob, at, hasSdr) || hasSdr > 1)
        return nullptr;
    b->hasSdr = hasSdr;
    if (b->hasSdr && !readCube(blob, at, b->sdr)) return nullptr;
    return b;
}

// Bases a look file names, read from looks/log_<base>.bin once.
std::shared_ptr<const LogBase> baseNamed(const std::string &name) {
    static std::mutex mutex;
    static std::map<std::string, std::shared_ptr<const LogBase>> cache;
    std::lock_guard<std::mutex> lock(mutex);
    auto it = cache.find(name);
    if (it != cache.end()) return it->second;
    std::vector<uint8_t> blob;
    if (!validLookName("log_" + name) || !readFile(engineDir() + "/looks/log_" + name + ".bin", blob)) return nullptr;
    size_t at = 8;
    uint32_t version = 0, kind = 0, type = 0;
    std::shared_ptr<LogBase> b;
    if (blob.size() > 20 && std::memcmp(blob.data(), "MCOLLOOK", 8) == 0 && readValue(blob, at, version) && version == 1 &&
        readValue(blob, at, kind) && kind == 20 && readValue(blob, at, type) && type == 0)
        b = parseBase(blob, at);
    if (!b || at != blob.size()) return nullptr;
    return cache[name] = b;
}

struct UserLut {
    uint32_t mode = 0;  // 0 log -> Rec.709, 1 log -> log
    Cube cube;
};

std::shared_ptr<const UserLut> userLut(int n) {
    static std::mutex mutex;
    static std::map<int, std::shared_ptr<const UserLut>> cache;
    std::lock_guard<std::mutex> lock(mutex);
    auto it = cache.find(n);
    if (it != cache.end()) return it->second;
    std::vector<uint8_t> blob;
    if (!readFile(engineDir() + "/user/log_lut_" + std::to_string(n), blob)) return nullptr;
    auto u = std::make_shared<UserLut>();
    size_t at = 8;
    uint32_t version = 0;
    if (blob.size() < 20 || std::memcmp(blob.data(), "MCLOGUSR", 8) != 0 || !readValue(blob, at, version) || version != 1 ||
        !readValue(blob, at, u->mode) || u->mode > 1 || !readCube(blob, at, u->cube) || at != blob.size())
        return nullptr;
    if (cache.size() > 8) cache.clear();
    return cache[n] = u;
}

double encode(uint32_t encoding, double x) {
    switch (encoding) {
    case kLogC3: {  // ARRI "ALEXA Log C Curve - Usage in VFX", EI 800
        constexpr double cut = 0.010591, a = 5.555556, b = 0.052272, c = 0.247190, d = 0.385537, e = 5.367655, f = 0.092809;
        return x > cut ? c * std::log10(a * x + b) + d : e * x + f;
    }
    case kLogC4: {  // ARRI LogC4 Specification
        const double a = (std::pow(2.0, 18.0) - 16.0) / 117.45, b = (1023.0 - 95.0) / 1023.0, c = 95.0 / 1023.0;
        const double s = (7 * std::log(2.0) * std::pow(2.0, 7 - 14 * c / b)) / (a * b);
        const double t = (std::pow(2.0, 14.0 * (-c / b) + 6.0) - 64.0) / a;
        return x >= t ? (std::log2(a * x + 64.0) - 6.0) / 14.0 * b + c : (x - t) / s;
    }
    case kAppleLog: {  // Apple Log Profile (constants as OpenColorIO carries them)
        constexpr double r0 = -0.05641088, rt = 0.01, c = 47.28711236, beta = 0.00964052, gamma = 0.08550479,
                         delta = 0.69336945;
        if (x >= rt) return gamma * std::log2(x + beta) + delta;
        if (x >= r0) return c * (x - r0) * (x - r0);
        return 0;
    }
    default:  // DJI D-Log (White Paper on D-Log and D-Gamut, 2017)
        return x <= 0.0078 ? 6.025 * x + 0.0929 : std::log10(x * 0.9892 + 0.0108) * 0.256663 + 0.584555;
    }
}

class LogRenderer : public Renderer {
public:
    std::shared_ptr<const LogBase> base;
    std::shared_ptr<const LogLook> look;  // its cube, when the look file is type 1
    std::shared_ptr<const UserLut> user;
    Mat3 rec709ToP3{};
    double scale = 1;
    double fit = 1;  // 适配: the exposure that puts the 18 % grey on the standard display level (see fitGain)

    bool hasDisplayLut() const { return (user && user->mode == 0) || base->hasSdr; }

    // Scene -> log code, through the look and a log -> log user LUT.
    Vec3 logCode(const Vec3 &scene) const {
        const double s = scale * fit;
        const Vec3 pp = {scene[0] * s, scene[1] * s, scene[2] * s};
        Vec3 g = xform(base->toLog, pp);
        Vec3 code = {encode(base->encoding, g[0]), encode(base->encoding, g[1]), encode(base->encoding, g[2])};
        if (look && look->look.n) code = look->look.at(code);
        if (user && user->mode == 1) code = user->cube.at(code);
        return code;
    }

    // Scene -> linear Rec.709 light of the maker's display (BT.1886).
    Vec3 light709(const Vec3 &scene) const {
        Vec3 code = logCode(scene);
        Vec3 signal = user && user->mode == 0 ? user->cube.at(code) : base->hasSdr ? base->sdr.at(code) : code;
        Vec3 lin709;
        for (int c = 0; c < 3; c++) lin709[c] = std::pow(std::min(std::max(signal[c], 0.0), 1.0), 2.4);
        return lin709;
    }

    void render(const Vec3 &scene, float out[3]) const override {
        style::clampToDisplay(pullToP3Gamut(xform(rec709ToP3, light709(scene)), 1.0), out);
    }

    // The maker's display LUTs sit the 18 % grey near 11 % light (a dim grading room, highlight headroom); the
    // project's standard is sRGB 118 (18.1 %). The exposure, found by bisection on the whole chain of this look,
    // that lands the grey there; 1 when the chain has no display LUT or cannot reach it.
    double fitGain() {
        if (!hasDisplayLut()) return 1;
        const double target = std::pow((118.0 / 255.0 + 0.055) / 1.055, 2.4);
        const double saveScale = scale, saveFit = fit;
        scale = 1;
        auto grey = [&](double gain) {
            fit = gain;
            Vec3 l = light709({0.18, 0.18, 0.18});
            return (l[0] + l[1] + l[2]) / 3;
        };
        double lo = std::log2(1.0 / 8), hi = std::log2(8.0), result = 1;
        if (grey(std::exp2(lo)) < target && grey(std::exp2(hi)) > target) {
            for (int i = 0; i < 40; i++) {
                const double mid = (lo + hi) / 2;
                (grey(std::exp2(mid)) < target ? lo : hi) = mid;
            }
            result = std::exp2((lo + hi) / 2);
        }
        scale = saveScale;
        fit = saveFit;
        return result;
    }

};

class LogStyle : public Style {
public:
    const char *id() const override { return "log"; }
    bool ownsKind(uint32_t kind) const override { return kind == 20; }

    std::shared_ptr<const Look> parse(uint32_t, const std::vector<uint8_t> &blob, size_t &at) const override {
        uint32_t type = 0;
        if (!readValue(blob, at, type)) return nullptr;
        auto l = std::make_shared<LogLook>();
        if (type == 0) {
            l->base = parseBase(blob, at);
            return l->base ? l : nullptr;
        }
        uint32_t length = 0;
        if (type != 1 || !readValue(blob, at, length) || length == 0 || length > 32 || at + length > blob.size()) return nullptr;
        l->baseName.assign(reinterpret_cast<const char *>(blob.data() + at), length);
        at += length;
        return readCube(blob, at, l->look) ? l : nullptr;
    }

    std::unique_ptr<Renderer> prepare(const std::shared_ptr<const Look> &file, const Key &key, const Vec3 &grey) const override {
        auto look = std::static_pointer_cast<const LogLook>(file);
        if (!look) return nullptr;
        auto r = std::make_unique<LogRenderer>();
        r->base = look->base ? look->base : baseNamed(look->baseName);
        if (!r->base) return nullptr;
        if (look->look.n) r->look = look;
        int n = int(style::param(key, "user_lut", 0, 0, 1e7f));
        if (n > 0 && !(r->user = userLut(n))) return nullptr;
        r->scale = style::proPhotoGain(grey, key);
        if (!(r->scale > 0)) return nullptr;
        if (style::param(key, "native", 0, 0, 1) < 0.5f) r->fit = r->fitGain();
        r->rec709ToP3 = mul(inv(kP3ToXyz), kSrgbToXyz);
        return r;
    }
};

}  // namespace

const Style &logStyle() {
    static const LogStyle style;
    return style;
}

}  // namespace mastercolor
