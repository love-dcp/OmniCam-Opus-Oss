// The Leica styles' view of a frame. They render the sensor's own RGB (master_style.h, sensorInput): the baker hands them the frame's
// linear light through the inverse CCM and divided by the frame's AWB gains, which is the source ProProc starts from and the one the
// cameras' firmware AWB samples in capture and preview (leica_capture.cpp). One chain then serves the white balance and the rendering
// alike, as in AnyCam (anycam/engines/m9.py solve_wb and render):
//
//   sensor RGB -> dual-DCP bridge under the scene white W (lens Adobe Standard -> Leica Adobe Standard, leica_wb.h) -> the Leica raw
//   -> times the Leica white-balance gain of W -> the camera's own kernel.
//
// W is the frame's own white (the lens profile's white of the sensor neutral 1 / gain), a firmware preset, or the firmware AWB's fixed
// point; the frame's CCT takes no part. Both ends come from one calibrator (Adobe).
#pragma once

#include <memory>
#include <vector>

#include "leica_wb.h"
#include "master_core.h"
#include "master_math.h"

namespace mastercolor {

// Each camera's standard rendering exposure (AnyCam BE): its raw = sensor RGB (the frame's 18 % grey at 0.18) x 2^(EV - BE), in [0, 1]
// of its white level, the same for its firmware AWB and its rendering.
constexpr double kM9BaselineEv = 0.60, kM240BaselineEv = 0.80, kM10rBaselineEv = 0.75;
// 2^(EV - BE) with the key's exposure compensation.
double leicaExposure(const Key &key, double baselineEv);

// Inverse HueSatMap rounds of the bridge on a path: the same for the AWB windows and the rendering of that path.
int leicaHsmRounds(Path path);

// The firmware AWB plane point of the key (awb_x, awb_y), put there by the capture (leica_capture.cpp) or the preview sampler.
bool leicaAwbPoint(const Key &key, int &x, int &y);

// The sensor neutral of the frame's own white (1 / Key::cameraGain, G = 1); false without gains.
bool leicaFrameNeutral(const Key &key, leicawb::Vec3 &neutral);

// A Leica camera's Adobe Standard profile: ColorMatrix (leica_wb.h), ForwardMatrix and HueSatMap (its look file).
leicawb::Profile leicaProfile(const leicawb::Mat3 &cm1, const leicawb::Mat3 &cm2, const detail::Mat3 &fm1, const detail::Mat3 &fm2,
                              double t1, double t2, int hue, int sat, const std::vector<float> &hs1, const std::vector<float> &hs2);

// Sensor RGB -> the Leica camera's white-balanced raw under the scene white: the frame's 18 % grey to 0.18 (the AWB windows'
// exposure), the bridge (times k: leicaExposure, times the white level in the kernel's units) and the camera's gain of that white.
class LeicaSensor {
public:
    // False without the lens' profile or the grey's luminance.
    bool prepare(const Key &key, const detail::Vec3 &greyScene, const leicawb::Profile &camera, const leicawb::Vec3 &white,
                 const leicawb::Vec3 &gain, double k);
    detail::Vec3 operator()(const detail::Vec3 &sensor) const;

private:
    std::unique_ptr<leicawb::Bridge> bridge_;
    leicawb::Vec3 gain_{};
    double scale_ = 1.0;
};

}  // namespace mastercolor
