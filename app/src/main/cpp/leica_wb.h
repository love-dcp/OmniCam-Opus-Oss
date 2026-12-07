// White balance of the Leica styles, platform independent and allocation-light so it can run per preview frame.
//
// The same-calibrator dual-DCP bridge always takes the scene light, estimated by the source's as-shot white; a white balance mode only
// chooses the Leica camera's gain (and the M10-R's CC0).
//   M9     firmware 1.216 bf547 AWB (bit exact on the block plane), its presets (daylight lock) and 63-step Kelvin table.
//          AWB input is the firmware's sparse lattice: 19 x 29 windows of the source camera RGB (R/G window and the
//          B window one column left), bridged once into M9 raw.
//   M10-R  camera white -> M10-R Adobe ColorMatrix gain -> firmware CM_LT / CM_HT white and CCT_fw (drives CC0);
//          or a given CCT / Duv through the firmware matrices.
//   M240   firmware 2.1.0.0 IMG-DSP-212 AWB (bit exact on the 30 x 30 block statistics, MakerNote 0x0301) on the windows bridged once
//          into M240 raw; or camera white / a given CCT / Duv -> gain, all inside the M240 Adobe Standard calibration.
//
// AnyCam (anycam/engines/m9.py, m10r.py, m240p.py, anycam/core/bridge.py) is the reference.
#pragma once

#include <array>
#include <cstdint>
#include <vector>

namespace leicawb {

using Mat3 = std::array<double, 9>;
using Vec3 = std::array<double, 3>;

// CIE 1960 (CCT, Duv) of an XYZ white: nearest point of the Planckian table (mired-uniform, 1667 .. 25000 K).
void cctDuv(const Vec3 &xyz, double &cct, double &duv);
Vec3 whiteFromCctDuv(double cct, double duv);

// 2-D HueSatMap ([hue][sat][3]: hue shift in degrees, saturation and value scale) on linear ProPhoto, and its fixed-point inverse.
Vec3 applyHueSat2d(const float *table, int hd, int sd, bool srgbEncoded, const Vec3 &pp);
Vec3 inverseHueSat2d(const float *table, int hd, int sd, const Vec3 &pp, int rounds = 24);

// Dual-illuminant Adobe Standard profile (2-D HueSatMap) or a ColorMatrix-only profile (hasFm false, no map).
struct Profile {
    Mat3 cm1{}, cm2{}, fm1{}, fm2{};
    bool hasFm = false;
    int hd = 0, sd = 0;                 // 0: no HueSatMap
    std::vector<float> hs1, hs2;        // [hue][sat][3]
    double t1 = 2856, t2 = 6504;
    bool hsmSrgb = false;

    double weight(double cct) const;
    Mat3 cm(double cct) const;
    Mat3 fm(double cct) const;
    // The HueSatMap interpolated at cct (empty without a map).
    std::vector<float> hueSat(double cct) const;
    // White XYZ (Y = 1) -> camera neutral (G = 1), and the CCT it was interpolated at.
    Vec3 neutralOfWhite(const Vec3 &xyz, double *cct = nullptr) const;
    // Camera neutral -> white XYZ (Y = 1), fixed point on the CCT the ColorMatrix is interpolated at.
    Vec3 whiteOfNeutral(const Vec3 &n, double *cct = nullptr) const;
};

// Source camera RGB -> target camera raw under one scene white (not white balanced; times the exposure bridge k).
class Bridge {
public:
    Bridge(const Profile &src, const Profile &dst, const Vec3 &white, double k, bool useHsm, int inverseRounds = 24);
    Vec3 operator()(const Vec3 &cam) const;

private:
    Mat3 toPp_{}, fromPp_{};
    std::vector<float> srcMap_, dstMap_;
    int shd_ = 0, ssd_ = 0, dhd_ = 0, dsd_ = 0;
    bool srcSrgb_ = false;
    int rounds_;
    double k_;
};

// Adobe Standard ColorMatrix1/2 (XYZ -> camera neutral) of the targets: M9 Digital Camera, LEICA M10-R, LEICA M (Typ 240).
extern const Mat3 kM9Cm1, kM9Cm2, kM10rCm1, kM10rCm2, kM240Cm1, kM240Cm2;

// ---------------------------------------------------------------- M9
struct M9Body {
    int32_t ref[8];
};
extern const M9Body kM9ReferenceBody, kM9FactoryBody;

class M9Awb {
public:
    // awb_p3.bin (the firmware's P3 parameter block).
    bool load(const std::vector<uint8_t> &p3);
    Vec3 gainAt(double x, double y, const M9Body &body = kM9ReferenceBody) const;
    void planeOfGain(const Vec3 &g, double &x, double &y, const M9Body &body = kM9ReferenceBody) const;
    // Presets: 0 daylight, 1 cloudy, 2 shade, 3 tungsten, 4 fluorescent, 5 flash, 6 preset6.
    void preset(int index, int &x, int &y) const;
    void kelvin(double k, int &x, int &y) const;
    // 600 blocks (20 x 30, row 0 / column 0 unused) of 14-bit (R, G, B) means; bv = APEX BV x 256; iso 0 = gate off.
    Vec3 run(const double *blocks600x3, int bv, int &x, int &y, const M9Body &body = kM9ReferenceBody, double iso = 0) const;

private:
    std::vector<uint8_t> p3_;
    int16_t xHi_ = 0, xLo_ = 0, yHi_ = 0, yLo_ = 0;
    std::array<int64_t, 14> cx_{}, cy_{};
    std::vector<int32_t> rowStart_, xBrk_, yBrk_, zoneId_;
    std::array<double, 63> kelvinX_{}, kelvinY_{};
    int16_t h16(size_t off) const;
    int zone(int64_t x, int64_t y) const;
    int aa03c(int bv, int zone) const;
    int aa768(int pct) const;
};

// The firmware sparse lattice of an image of h x w: window rows (19), R/G window columns (29), B window columns (29), size.
void m9Lattice(int h, int w, int ys[19], int xs[29], int xbs[29], int &wy, int &wx);

// white: the dual-DCP bridge's white, the scene light (every mode estimates it by the source's as-shot white); gain and (x, y): the M9's
// white balance of the mode.
struct M9Result {
    Vec3 white{}, gain{};
    int x = 0, y = 0;
};

// rg / bp: 551 window means each (row-major 19 x 29) of linear source camera RGB in [0, 1] of white level. scene: the bridge's white.
// k: exposure bridge into M9 raw; bv: metered BV x 256. The firmware AWB runs once on the bridged M9 raw. hsmRounds: inverse HueSatMap
// rounds of the bridge (4 reproduces 24 on the test set; see tools/mastercolor/leica_wb_check.cpp).
M9Result m9Auto(const Profile &src, const Profile &m9, const M9Awb &awb, const float *rg551x3, const float *bp551x3, const Vec3 &scene,
                double k, int bv, bool useHsm = true, const M9Body &body = kM9ReferenceBody, double iso = 0, int hsmRounds = 24);
M9Result m9Preset(const Profile &src, const M9Awb &awb, const Vec3 &srcNeutral, int preset, const M9Body &body = kM9ReferenceBody);
M9Result m9Kelvin(const Profile &src, const M9Awb &awb, const Vec3 &srcNeutral, double kelvin, const M9Body &body = kM9ReferenceBody);
M9Result m9Camera(const Profile &src, const Profile &m9, const M9Awb &awb, const Vec3 &srcNeutral, const M9Body &body = kM9ReferenceBody);

// ---------------------------------------------------------------- M10-R
struct M10rFirmware {
    Mat3 cmLt{}, cmHt{}, xyzToPro{};
    double tLt = 2850, tHt = 6807;
};
struct M10rResult {
    Vec3 whiteScene{}, whiteFw{}, gain{};
    double cctScene = 0, cctFw = 0;
    Mat3 cc0{};
};
// cct <= 0: camera white from the source neutral; otherwise the given CCT / Duv.
M10rResult m10rWb(const Profile &src, const Profile &adobe, const M10rFirmware &fw, const Vec3 &srcNeutral, double cct = 0, double duv = 0);
Mat3 m10rCc0(const M10rFirmware &fw, const Vec3 &whiteFw, double cctFw);

// The CA9 AWB (Leica-M10R引擎/engine/m10r_awb.py is the reference; parameters: tools/mastercolor/m10r_awb.py).
class M10rAwb {
public:
    // m10r_awb.bin
    bool load(const std::vector<uint8_t> &blob);
    // 64 x 64 x (R, G, B) block means in 14-bit raw codes; extBv = APEX BV x 256 + 256. Gives the Q8 gains (R, 256, B) and the plane point.
    void run(const uint16_t *rgb4096x3, int extBv, int gains[3], int &x, int &y, int mode = 1) const;
    void gainsAt(int x, int y, int gains[3]) const;
    // Presets in menu order (0 .. 7) and the 63-step Kelvin ladder (2000 .. 13100 K).
    void preset(int index, int &x, int &y) const;
    void kelvin(double k, int &x, int &y) const;

private:
    int16_t axis_[4]{}, pct_[3]{}, bvDiff_[6]{}, z1_[3]{}, defX_[17]{}, defY_[17]{};
    int32_t bvCurves_[8][8]{};
    int16_t presets_[8][2]{}, kelvin_[63][2]{};
    uint16_t thresh_[4]{}, calib_[8]{};
    std::vector<uint8_t> zoneLut_;
    int sb_ = 0, r8_ = 0, sl_ = 0, r5_ = 0;
    int bvWeight(int cid, int extBv) const;
    void bvDiffWeights(int extBv, int &dwSmall, int &dwDiffNeg) const;
    int pctWeight(int p) const;
};

M10rResult m10rGainAtPoint(const Profile &src, const M10rFirmware &fw, const M10rAwb &awb, const Vec3 &srcNeutral, int x, int y);
M10rResult m10rPreset(const Profile &src, const M10rFirmware &fw, const M10rAwb &awb, const Vec3 &srcNeutral, int preset);
M10rResult m10rKelvin(const Profile &src, const M10rFirmware &fw, const M10rAwb &awb, const Vec3 &srcNeutral, double kelvin);

// Uniform 64 x 64 active-frame block grid on a frame of h x w: window rows/cols and size.
void m10rLattice(int h, int w, int ys[64], int xs[64], int &wy, int &wx);

struct M10rAwbResult {
    Vec3 white{}, neutral{};
    Mat3 cc0{};
    int gains[3] = {0, 256, 0};
    int x = 0, y = 0;
};

// rgb: 4096 block means (row major 64 x 64) of linear source camera RGB in [0, 1] of its clip. scene: the bridge's white, the scene light.
// k: exposure bridge into the M10-R raw (1.0 = white level 15000); bv: metered BV x 256 (extBv = bv + 256).
M10rAwbResult m10rAuto(const Profile &src, const Profile &m10r, const M10rFirmware &fw, const M10rAwb &awb, const float *rgb4096x3,
                       const Vec3 &scene, double k, int bv, int hsmRounds = 24);

// ---------------------------------------------------------------- M240
struct M240Result {
    Vec3 whiteScene{}, gain{};
    double cctScene = 0;
};
M240Result m240Wb(const Profile &src, const Profile &adobe, const Vec3 &srcNeutral, double cct = 0, double duv = 0);

// The DSP AWB (Leica-M240引擎/白平衡/firmware.py is the reference; parameters: tools/mastercolor/m240_awb.py).
class M240Awb {
public:
    // m240_awb.bin
    bool load(const std::vector<uint8_t> &blob);
    // 30 x 30 x (R, Gr, Gb, B) blocks as the camera's statistics (8 x 8 window sum of each colour plane >> 4), on the ISO 200 path
    // (8 x 8 blocks); bv = APEX BV x 256. Gives the Q8 gains (R, 256, B) and the plane point.
    void run(const uint32_t *blocks900x4, int bv, int gains[3], int &x, int &y) const;
    void gainsAt(int x, int y, int gains[3]) const;
    // Presets in menu order (0 .. 7) and the 63-step Kelvin ladder (2000 .. 13100 K; slot 63 is unused).
    void preset(int index, int &x, int &y) const;
    void kelvin(double k, int &x, int &y) const;

private:
    int16_t axis_[4]{}, pct_[3]{}, defX_[16]{}, defY_[16]{}, bvCurves_[8][7]{}, presets_[8][2]{}, kelvin_[64][2]{}, z0_[3]{}, locus_[7]{};
    uint16_t thresh_[6]{}, calib_[8]{};
    std::vector<int32_t> xBounds_, ptr_, yBounds_, zones_;
    int zone(int x, int y) const;
    int bvWeight(int bv, int cluster) const;
    int pctWeight(int pct) const;
};

M240Result m240Preset(const Profile &src, const M240Awb &awb, const Vec3 &srcNeutral, int preset);
M240Result m240Kelvin(const Profile &src, const M240Awb &awb, const Vec3 &srcNeutral, double kelvin);

// The firmware's 30 x 30 window grid (the 2000 x 2992 colour planes of the 4000 x 5984 sensor) scaled to a frame of h x w: window
// rows and columns (top left) and the window size.
void m240Lattice(int h, int w, int ys[30], int xs[30], int &wy, int &wx);

struct M240AwbResult {
    Vec3 white{}, neutral{};
    int gains[3] = {0, 256, 0};
    int x = 0, y = 0;
};

// rgb: 900 window means (row major 30 x 30) of linear source camera RGB in [0, 1] of its clip. scene: the bridge's white, the scene
// light. k: exposure bridge into the M240 raw (1.0 = white level 15000); bv: metered BV x 256. The firmware AWB runs once.
M240AwbResult m240Auto(const Profile &src, const Profile &m240, const M240Awb &awb, const float *rgb900x3, const Vec3 &scene, double k,
                       int bv, int hsmRounds = 24);

}  // namespace leicawb
