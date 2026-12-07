// What the Leica styles do with the light their firmware clips (setting "enhance", 0 = the firmware's own clip). Up to the knee, the
// tone curve's 0.9 (sRGB 229, about two stops over the grey), nothing changes.
//   soft shoulder   the light between the knee and the phone's sensor clip is folded into what the firmware's curve has left above the
//                   knee: the same slope at the knee, the end of the curve at the sensor clip.
//   extension       the light goes on past the knee on a power law into the HDR master, from which both the firmware's own picture and
//                   the HDR brightness are found back (style_m9.cpp).
#pragma once

#include <algorithm>
#include <cmath>
#include <vector>

#include "master_math.h"

namespace mastercolor {

class LeicaHighlight {
public:
    // `curve`: sRGB-encoded output by tone index; `sensorClip`: the tone index of the phone's sensor clip (a neutral).
    LeicaHighlight(std::vector<double> curve, double sensorClip) : curve_(std::move(curve)) {
        const int n = int(curve_.size());
        int k = 1;
        while (k < n - 2 && curve_[size_t(k)] < 0.9) ++k;
        knee_ = k;
        light_ = detail::srgbDecode(curve_[size_t(k)]);
        // Log slope by least squares over +-12 %: the table has 8-bit steps.
        double sx = 0, sy = 0, sxx = 0, sxy = 0, m = 0;
        for (int i = int(k * 0.88); i < std::min(int(k * 1.12), n); ++i) {
            const double x = std::log(double(i) / k), y = std::log(detail::srgbDecode(curve_[size_t(i)]));
            sx += x, sy += y, sxx += x * x, sxy += x * y, m += 1;
        }
        slope_ = (m * sxy - sx * sy) / (m * sxx - sx * sx);
        const double room = std::log((n - 1) / knee_), range = std::log(std::max(sensorClip, 1.0) / knee_);
        bend_ = range > room ? 1.0 / (1.0 / room - 1.0 / range) : 0.0;
        range_ = std::max(range, 0.0);
    }

    double knee() const { return knee_; }
    double kneeLight() const { return light_; }
    // Log range of the tone index between the knee and the sensor clip, and the curve's log slope at the knee.
    double range() const { return range_; }
    double slope() const { return slope_; }

    // Soft shoulder: tone index -> sRGB-encoded output. `x` above the knee.
    double soft(double x) const {
        const double u = std::log(x / knee_);
        return at(bend_ > 0 ? knee_ * std::exp(u / (1.0 + u / bend_)) : x);
    }

    // Extension: tone index above the knee -> the master's light, continuous with the curve at the knee.
    static constexpr double kMasterSlope = 0.6;
    double extended(double x) const { return light_ * std::pow(x / knee_, kMasterSlope); }
    // The firmware's own linear light for the master's light (the identity up to the knee).
    double firmware(double light) const {
        return light <= light_ ? light : detail::srgbDecode(at(knee_ * std::pow(light / light_, 1.0 / kMasterSlope)));
    }

private:
    double at(double x) const {
        const double last = double(curve_.size() - 1);
        x = std::min(x, last);
        const size_t i = std::min(size_t(x), curve_.size() - 2);
        return curve_[i] + (curve_[i + 1] - curve_[i]) * (x - double(i));
    }

    std::vector<double> curve_;
    double knee_ = 1, light_ = 1, slope_ = 1, bend_ = 0, range_ = 0;
};

}  // namespace mastercolor
