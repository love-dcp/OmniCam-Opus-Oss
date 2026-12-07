// The Leica styles' view of a frame; see leica_frame.h.
#include "leica_frame.h"

#include <cmath>

#include "master_style.h"

namespace mastercolor {

using namespace detail;

double leicaExposure(const Key &key, double baselineEv) { return std::exp2(double(style::exposure(key)) - baselineEv); }

int leicaHsmRounds(Path path) { return path == Path::Preview ? 4 : 24; }

bool leicaAwbPoint(const Key &key, int &x, int &y) {
    const auto px = key.params.find("awb_x"), py = key.params.find("awb_y");
    if (px == key.params.end() || py == key.params.end()) return false;
    x = int(std::lround(px->second)), y = int(std::lround(py->second));
    return true;
}

bool leicaFrameNeutral(const Key &key, leicawb::Vec3 &neutral) {
    const auto &g = key.cameraGain;
    if (!(g[0] > 0 && g[1] > 0 && g[2] > 0)) return false;
    neutral = {double(g[1]) / g[0], 1.0, double(g[1]) / g[2]};
    return true;
}

leicawb::Profile leicaProfile(const leicawb::Mat3 &cm1, const leicawb::Mat3 &cm2, const Mat3 &fm1, const Mat3 &fm2, double t1, double t2,
                              int hue, int sat, const std::vector<float> &hs1, const std::vector<float> &hs2) {
    leicawb::Profile p;
    p.cm1 = cm1, p.cm2 = cm2, p.fm1 = fm1, p.fm2 = fm2, p.hasFm = true;
    p.t1 = t1, p.t2 = t2, p.hd = hue, p.sd = sat, p.hs1 = hs1, p.hs2 = hs2, p.hsmSrgb = false;
    return p;
}

bool LeicaSensor::prepare(const Key &key, const Vec3 &greyScene, const leicawb::Profile &camera, const leicawb::Vec3 &white,
                          const leicawb::Vec3 &gain, double k) {
    leicawb::Profile src;
    if (!sceneLensProfile(key.lens, src)) return false;
    const double greyY = kProPhotoToXyz[3] * greyScene[0] + kProPhotoToXyz[4] * greyScene[1] + kProPhotoToXyz[5] * greyScene[2];
    if (!(greyY > 0) || !(k > 0)) return false;
    scale_ = 0.18 / greyY;
    gain_ = gain;
    bridge_ = std::make_unique<leicawb::Bridge>(src, camera, white, k, true, leicaHsmRounds(key.path));
    return true;
}

Vec3 LeicaSensor::operator()(const Vec3 &sensor) const {
    const Vec3 r = (*bridge_)({sensor[0] * scale_, sensor[1] * scale_, sensor[2] * scale_});
    return {r[0] * gain_[0], r[1] * gain_[1], r[2] * gain_[2]};
}

}  // namespace mastercolor
