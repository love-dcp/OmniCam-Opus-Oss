// White balance of the Leica styles; see leica_wb.h. AnyCam is the reference for every formula here.
#include "leica_wb.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace leicawb {
namespace {

constexpr Mat3 kProPhotoToXyz = {0.7976749, 0.1351917, 0.0313534, 0.2880402, 0.7118741, 0.0000857, 0.0, 0.0, 0.8252100};
constexpr Mat3 kBradford = {0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296};
constexpr Vec3 kD50 = {0.9642, 1.0, 0.8249};
constexpr Vec3 kD65 = {0.95047, 1.0, 1.08883};

Mat3 mul(const Mat3 &a, const Mat3 &b) {
    Mat3 r{};
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j];
    return r;
}
Mat3 inv(const Mat3 &m) {
    const double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5], g = m[6], h = m[7], i = m[8];
    const double A = e * i - f * h, B = -(d * i - f * g), C = d * h - e * g;
    const double det = a * A + b * B + c * C;
    return {A / det, -(b * i - c * h) / det, (b * f - c * e) / det,
            B / det, (a * i - c * g) / det, -(a * f - c * d) / det,
            C / det, -(a * h - b * g) / det, (a * e - b * d) / det};
}
Vec3 xform(const Mat3 &m, const Vec3 &v) {
    return {m[0] * v[0] + m[1] * v[1] + m[2] * v[2], m[3] * v[0] + m[4] * v[1] + m[5] * v[2], m[6] * v[0] + m[7] * v[1] + m[8] * v[2]};
}
Mat3 diag(double a, double b, double c) { return {a, 0, 0, 0, b, 0, 0, 0, c}; }
Mat3 mix(const Mat3 &a, const Mat3 &b, double w) {
    Mat3 r;
    for (int i = 0; i < 9; i++) r[i] = a[i] * (1.0 - w) + b[i] * w;
    return r;
}
// Bradford: diag(B dst / B src) in cone space.
Mat3 cat(const Vec3 &src, const Vec3 &dst) {
    const Vec3 s = xform(kBradford, src), d = xform(kBradford, dst);
    return mul(mul(inv(kBradford), diag(d[0] / s[0], d[1] / s[1], d[2] / s[2])), kBradford);
}
const Mat3 &xyzToProPhoto() {
    static const Mat3 m = inv(kProPhotoToXyz);
    return m;
}

// Python semantics on integers: floor division, truncating division (firmware), arithmetic shifts.
int64_t floorDiv(int64_t a, int64_t b) {
    int64_t q = a / b;
    if ((a % b != 0) && ((a < 0) != (b < 0))) --q;
    return q;
}
int64_t tdiv(int64_t a, int64_t b) {
    const int64_t q = std::llabs(a) / std::llabs(b);
    return ((a < 0) != (b < 0)) ? -q : q;
}
int64_t shr(int64_t a, int n) { return floorDiv(a, int64_t(1) << n); }
int64_t shl(int64_t a, int n) { return a * (int64_t(1) << n); }
double fmod6(double h) { return h - 6.0 * std::floor(h / 6.0); }

// ---------------------------------------------------------------- Planckian table (CIE 1960 uv)
constexpr int kLocus = 20001;
struct Locus {
    std::vector<double> t, u, v;
    Locus() : t(kLocus), u(kLocus), v(kLocus) {
        const double m0 = 1e6 / 25000.0, m1 = 1e6 / 1667.0;
        for (int i = 0; i < kLocus; i++) {
            const double mired = m0 + (m1 - m0) * i / (kLocus - 1);
            const double T = 1e6 / mired;
            t[i] = T;
            u[i] = (0.860117757 + 1.54118254e-4 * T + 1.28641212e-7 * T * T) / (1.0 + 8.42420235e-4 * T + 7.08145163e-7 * T * T);
            v[i] = (0.317398726 + 4.22806245e-5 * T + 4.20481691e-8 * T * T) / (1.0 - 2.89741816e-5 * T + 1.61456053e-7 * T * T);
        }
    }
};
const Locus &locus() {
    static const Locus l;
    return l;
}

// ---------------------------------------------------------------- 2-D HueSatMap (anycam/core/gpu.py)
void rgbToHsv(const Vec3 &c, double &h, double &s, double &v) {
    const double mx = std::max(c[0], std::max(c[1], c[2])), mn = std::min(c[0], std::min(c[1], c[2])), d = mx - mn;
    const double ds = d > 1e-7 ? d : 1.0;
    if (mx == c[0]) h = fmod6((c[1] - c[2]) / ds);
    else if (mx == c[1]) h = (c[2] - c[0]) / ds + 2.0;
    else h = (c[0] - c[1]) / ds + 4.0;
    if (!(d > 1e-7)) h = 0.0;
    s = mx > 1e-7 ? d / std::max(mx, 1e-7) : 0.0;
    v = mx;
}
Vec3 hsvToRgb(double h, double s, double v) {
    h = fmod6(h);
    const double c = v * s, x = c * (1.0 - std::fabs(h - 2.0 * std::floor(h / 2.0) - 1.0)), m = v - c;
    const int i = std::min(std::max(int(std::floor(h)), 0), 5);
    static constexpr int kR[6] = {0, 1, 2, 2, 1, 0}, kG[6] = {1, 0, 0, 1, 2, 2}, kB[6] = {2, 2, 1, 0, 0, 1};
    const double val[3] = {c, x, 0.0};   // 0: c, 1: x, 2: 0
    return {val[kR[i]] + m, val[kG[i]] + m, val[kB[i]] + m};
}
void lookup(const float *t, int hd, int sd, double h, double s, double out[3]) {
    const double hs = h * hd / 6.0, ss = s * (sd - 1);
    const double h0f = std::floor(hs), hf = hs - h0f;
    int h0 = int(h0f) % hd;
    if (h0 < 0) h0 += hd;
    const int h1 = (h0 + 1) % hd;
    const int s0 = std::min(std::max(int(std::floor(ss)), 0), sd - 2);
    const double sf = ss - s0;
    const float *a = t + (size_t(h0) * sd + s0) * 3, *b = t + (size_t(h1) * sd + s0) * 3;
    for (int c = 0; c < 3; c++)
        out[c] = (a[c] * (1.0 - hf) + b[c] * hf) * (1.0 - sf) + (a[3 + c] * (1.0 - hf) + b[3 + c] * hf) * sf;
}
Vec3 applyHsm(const float *t, int hd, int sd, bool srgb, Vec3 pp) {
    if (srgb)
        for (double &x : pp) x = std::pow(std::max(x, 0.0), 1.0 / 2.2);
    double h, s, v, m[3];
    rgbToHsv(pp, h, s, v);
    lookup(t, hd, sd, h, s, m);
    Vec3 out = hsvToRgb(h + m[0] * 6.0 / 360.0, std::min(std::max(s * m[1], 0.0), 1.0), std::max(v * m[2], 0.0));
    if (srgb)
        for (double &x : out) x = std::pow(x, 2.2);
    return out;
}
Vec3 inverseHsm(const float *t, int hd, int sd, const Vec3 &pp, int rounds) {
    const Vec3 c = {std::max(pp[0], 0.0), std::max(pp[1], 0.0), std::max(pp[2], 0.0)};
    double h1, s1, v1, m[3];
    rgbToHsv(c, h1, s1, v1);
    double h = h1, s = s1;
    for (int r = 0; r < rounds; r++) {
        lookup(t, hd, sd, h, s, m);
        h = fmod6(h1 - m[0] * 6.0 / 360.0);
        s = std::min(std::max(s1 / std::max(m[1], 1e-4), 0.0), 1.0);
    }
    lookup(t, hd, sd, h, s, m);
    return hsvToRgb(h, s, v1 / std::max(m[2], 1e-4));
}

}  // namespace

Vec3 applyHueSat2d(const float *table, int hd, int sd, bool srgbEncoded, const Vec3 &pp) { return applyHsm(table, hd, sd, srgbEncoded, pp); }
Vec3 inverseHueSat2d(const float *table, int hd, int sd, const Vec3 &pp, int rounds) { return inverseHsm(table, hd, sd, pp, rounds); }

// ---------------------------------------------------------------- CCT / Duv
void cctDuv(const Vec3 &xyz, double &cct, double &duv) {
    const Locus &L = locus();
    const double denom = std::max(1e-12, xyz[0] + 15.0 * xyz[1] + 3.0 * xyz[2]);
    const double u = 4.0 * xyz[0] / denom, v = 6.0 * xyz[1] / denom;
    auto dist = [&](int i) { return (L.u[i] - u) * (L.u[i] - u) + (L.v[i] - v) * (L.v[i] - v); };
    // Coarse every 32nd node, then every node within +-64 of the best: the squared distance along the locus is unimodal
    // around its minimum, so this finds numpy's argmin (first index on ties).
    int best = 0;
    double bd = dist(0);
    for (int i = 32; i < kLocus; i += 32) {
        const double d = dist(i);
        if (d < bd) bd = d, best = i;
    }
    const int lo = std::max(0, best - 64), hi = std::min(kLocus - 1, best + 64);
    best = lo, bd = dist(lo);
    for (int i = lo + 1; i <= hi; i++) {
        const double d = dist(i);
        if (d < bd) bd = d, best = i;
    }
    cct = L.t[best];
    const double sgn = (v - L.v[best]) > 0 ? 1.0 : ((v - L.v[best]) < 0 ? -1.0 : 0.0);
    duv = sgn * std::hypot(u - L.u[best], v - L.v[best]);
}

Vec3 whiteFromCctDuv(double cct, double duv) {
    const Locus &L = locus();
    const double tc = std::min(std::max(cct, L.t[kLocus - 1]), L.t[0]);
    // t descends with the index: binary search, then the nearest of the two neighbours (first on ties).
    int lo = 0, hi = kLocus - 1;
    while (hi - lo > 1) {
        const int mid = (lo + hi) / 2;
        if (L.t[mid] >= tc) lo = mid; else hi = mid;
    }
    const int i = std::fabs(L.t[lo] - tc) <= std::fabs(L.t[hi] - tc) ? lo : hi;
    const double u0 = L.u[i], v0 = L.v[i];
    const int ilo = std::max(0, i - 1), ihi = std::min(kLocus - 1, i + 1);
    const double tu = L.u[ihi] - L.u[ilo], tv = L.v[ihi] - L.v[ilo];
    double nu = -tv, nv = tu;
    const double len = std::max(1e-12, std::hypot(nu, nv));
    nu /= len, nv /= len;
    if (nv < 0) nu = -nu, nv = -nv;
    const double uu = u0 + duv * nu, vv = v0 + duv * nv;
    const double d = 2.0 * uu - 8.0 * vv + 4.0, x = 3.0 * uu / d, y = 2.0 * vv / d;
    return {x / y, 1.0, (1.0 - x - y) / y};
}

// ---------------------------------------------------------------- Profile
double Profile::weight(double cct) const {
    if (std::fabs(t2 - t1) < 1e-6) return 0.5;
    return std::min(std::max((1.0 / cct - 1.0 / t1) / (1.0 / t2 - 1.0 / t1), 0.0), 1.0);
}
Mat3 Profile::cm(double cct) const { return mix(cm1, cm2, weight(cct)); }
Mat3 Profile::fm(double cct) const { return mix(fm1, fm2, weight(cct)); }
std::vector<float> Profile::hueSat(double cct) const {
    const double w = weight(cct);
    std::vector<float> out(hs1.size());
    for (size_t i = 0; i < out.size(); i++) out[i] = float(hs1[i] * (1.0 - w) + hs2[i] * w);
    return out;
}

Vec3 Profile::neutralOfWhite(const Vec3 &xyz, double *cctOut) const {
    double cct, duv;
    cctDuv(xyz, cct, duv);
    const Vec3 n = xform(cm(cct), xyz);
    if (cctOut) *cctOut = cct;
    return {n[0] / n[1], 1.0, n[2] / n[1]};
}

Vec3 Profile::whiteOfNeutral(const Vec3 &n, double *cctOut) const {
    double cct = 5000.0, duv;
    Vec3 xyz = kD65;
    for (int r = 0; r < 30; r++) {
        xyz = xform(inv(cm(cct)), n);
        xyz = {xyz[0] / xyz[1], 1.0, xyz[2] / xyz[1]};
        double next;
        cctDuv(xyz, next, duv);
        if (std::fabs(1.0 / next - 1.0 / cct) < 1e-9) break;
        cct = next;
    }
    if (cctOut) *cctOut = cct;
    return xyz;
}

// ---------------------------------------------------------------- Bridge
Bridge::Bridge(const Profile &src, const Profile &dst, const Vec3 &white, double k, bool useHsm, int inverseRounds)
    : rounds_(inverseRounds), k_(k) {
    double sc, dc;
    const Vec3 ns = src.neutralOfWhite(white, &sc), nd = dst.neutralOfWhite(white, &dc);
    const double ws = src.weight(sc), wd = dst.weight(dc);
    if (src.hasFm) {
        toPp_ = mul(mul(xyzToProPhoto(), mix(src.fm1, src.fm2, ws)), diag(1.0 / ns[0], 1.0 / ns[1], 1.0 / ns[2]));
    } else {
        const Mat3 ic = inv(src.cm(sc));
        const double s = 1.0 / xform(ic, ns)[1];
        Mat3 sic = ic;
        for (double &x : sic) x *= s;
        toPp_ = mul(mul(xyzToProPhoto(), cat(white, kD50)), sic);
    }
    if (dst.hasFm) {
        fromPp_ = mul(mul(diag(nd[0], nd[1], nd[2]), inv(mix(dst.fm1, dst.fm2, wd))), kProPhotoToXyz);
    } else {
        const Mat3 ic = inv(dst.cm(dc));
        const double s = 1.0 / xform(ic, nd)[1];
        Mat3 sic = ic;
        for (double &x : sic) x *= s;
        fromPp_ = inv(mul(mul(xyzToProPhoto(), cat(white, kD50)), sic));
    }
    auto mapAt = [](const Profile &p, double w, std::vector<float> &out) {
        out.resize(p.hs1.size());
        for (size_t i = 0; i < out.size(); i++) out[i] = float(p.hs1[i] * (1.0 - w) + p.hs2[i] * w);
    };
    if (useHsm && src.hd > 0) mapAt(src, ws, srcMap_), shd_ = src.hd, ssd_ = src.sd, srcSrgb_ = src.hsmSrgb;
    if (useHsm && dst.hd > 0) mapAt(dst, wd, dstMap_), dhd_ = dst.hd, dsd_ = dst.sd;
}

Vec3 Bridge::operator()(const Vec3 &cam) const {
    Vec3 pp = xform(toPp_, cam);
    for (double &x : pp) x = std::max(x, 0.0);
    if (shd_) pp = applyHsm(srcMap_.data(), shd_, ssd_, srcSrgb_, pp);
    if (dhd_) pp = inverseHsm(dstMap_.data(), dhd_, dsd_, pp, rounds_);
    const Vec3 r = xform(fromPp_, pp);
    return {r[0] * k_, r[1] * k_, r[2] * k_};
}

const Mat3 kM9Cm1 = {0.6433, -0.2244, 0.0626, -0.2873, 0.9694, 0.3728, -0.0204, 0.1456, 0.8029};
const Mat3 kM9Cm2 = {0.6687, -0.1751, -0.0291, -0.3556, 1.1373, 0.2492, -0.0548, 0.2204, 0.7146};
const Mat3 kM10rCm1 = {0.6341, -0.3301, 0.0255, -0.4841, 1.2726, 0.2354, -0.0687, 0.1987, 0.6538};
const Mat3 kM10rCm2 = {0.5296, -0.1881, -0.0423, -0.5483, 1.3367, 0.2327, -0.1226, 0.2594, 0.555};
const Mat3 kM240Cm1 = {0.7943, -0.2597, -0.0716, -0.4639, 1.4357, 0.0141, -0.0587, 0.2188, 0.7608};
const Mat3 kM240Cm2 = {0.7199, -0.2140, -0.0712, -0.4005, 1.3327, 0.0649, -0.0810, 0.2521, 0.6673};

// ---------------------------------------------------------------- M9 bf547
const M9Body kM9FactoryBody = {{1857, 3353, 4152, 4171, 1550, 1306, 2453, 2492}};
const M9Body kM9ReferenceBody = {{2110, 3858, 4596, 4621, 1719, 1492, 2644, 2684}};

namespace {
constexpr int kPresetOffsets[7][2] = {{0x1F2, 0x200}, {0x1F8, 0x206}, {0x1F6, 0x204}, {0x1EC, 0x1FA},
                                      {0x1EE, 0x1FC}, {0x1F0, 0x1FE}, {0x1F4, 0x202}};
double kelvinStep(int i) {   // 2000..5000 step 100, 5200..8000 step 200, 8300..13100 step 300
    if (i <= 30) return 2000.0 + 100.0 * i;
    if (i <= 45) return 5200.0 + 200.0 * (i - 31);
    return 8300.0 + 300.0 * (i - 46);
}
void interpolateKelvin(double k, int &i, double &t) {
    const double kc = std::min(std::max(k, 2000.0), 13100.0);
    i = 0;
    while (i < 61 && kelvinStep(i + 1) < kc) i++;
    const double a = kelvinStep(i), b = kelvinStep(i + 1);
    t = kc <= a ? 0.0 : (kc - a) / (b - a);
}
void refQ13(const M9Body &body, int64_t &r0, int64_t &b0, int64_t &r1, int64_t &b1) {
    const int64_t g0 = body.ref[2] + body.ref[3], g1 = body.ref[6] + body.ref[7];
    r0 = floorDiv(shl(body.ref[0], 13), g0);
    b0 = floorDiv(shl(body.ref[1], 13), g0);
    r1 = floorDiv(shl(body.ref[4], 13), g1);
    b1 = floorDiv(shl(body.ref[5], 13), g1);
}
int a9dc0(int64_t val, const int32_t *arr, int n) {
    if (val < 0 || n <= 0 || val >= arr[n - 1]) return -1;
    int lo = 0, hi = n;
    while (lo <= hi) {
        const int mid = (lo + hi) >> 1;
        if (val < arr[mid]) hi = mid - 1; else lo = mid + 1;
    }
    return lo;
}
}  // namespace

int16_t M9Awb::h16(size_t off) const {
    int16_t v;
    std::memcpy(&v, p3_.data() + off, 2);
    return v;
}

bool M9Awb::load(const std::vector<uint8_t> &p3) {
    if (p3.size() < 0x8B4) return false;
    p3_ = p3;
    xHi_ = h16(2), xLo_ = h16(4), yHi_ = h16(6), yLo_ = h16(8);
    for (int i = 0; i < 14; i++) cx_[i] = h16(0x10 + 2 * i), cy_[i] = h16(0x38 + 2 * i);
    uint32_t nx, ny;
    std::memcpy(&nx, p3_.data() + 0x208, 4);
    std::memcpy(&ny, p3_.data() + 0x2D4, 4);
    if (p3_.size() < 0x8B4 + size_t(ny) * 4 || 0x20C + nx * 4 > 0x2D4 || 0x2D8 + nx * 4 > 0x3A0) return false;
    auto ints = [&](size_t off, uint32_t n, std::vector<int32_t> &out) {
        out.resize(n);
        std::memcpy(out.data(), p3_.data() + off, size_t(n) * 4);
    };
    ints(0x20C, nx, rowStart_);
    rowStart_.push_back(int32_t(ny));
    ints(0x2D8, nx, xBrk_);
    ints(0x3A0, ny, yBrk_);
    ints(0x8B4, ny, zoneId_);
    for (int i = 0; i < 63; i++) kelvinX_[i] = h16(0xD6 + 2 * i), kelvinY_[i] = h16(0x156 + 2 * i);
    return true;
}

Vec3 M9Awb::gainAt(double x, double y, const M9Body &body) const {
    int64_t r0, b0, r1, b1;
    refQ13(body, r0, b0, r1, b1);
    const double rq = r1 + (x - xLo_) * double(r0 - r1) / double(xHi_ - xLo_);
    const double bq = b1 + (y - yLo_) * double(b0 - b1) / double(yHi_ - yLo_);
    return {4096.0 / rq, 1.0, 4096.0 / bq};
}

void M9Awb::planeOfGain(const Vec3 &g, double &x, double &y, const M9Body &body) const {
    int64_t r0, b0, r1, b1;
    refQ13(body, r0, b0, r1, b1);
    const double rq = 4096.0 / g[0] * g[1], bq = 4096.0 / g[2] * g[1];
    x = xLo_ + (rq - r1) * (xHi_ - xLo_) / double(r0 - r1);
    y = yLo_ + (bq - b1) * (yHi_ - yLo_) / double(b0 - b1);
}

void M9Awb::preset(int index, int &x, int &y) const {
    index = std::min(std::max(index, 0), 6);
    x = h16(kPresetOffsets[index][0]);
    y = h16(kPresetOffsets[index][1]);
}

void M9Awb::kelvin(double k, int &x, int &y) const {
    int i = 0;
    double t = 0.0;
    interpolateKelvin(k, i, t);
    x = int(std::nearbyint(kelvinX_[i] + (kelvinX_[i + 1] - kelvinX_[i]) * t));
    y = int(std::nearbyint(kelvinY_[i] + (kelvinY_[i + 1] - kelvinY_[i]) * t));
}

int M9Awb::zone(int64_t x, int64_t y) const {
    const int ix = a9dc0(x, xBrk_.data(), int(xBrk_.size()));
    if (ix == -1) return 0;
    const int s = rowStart_[ix], e = rowStart_[ix + 1];
    const int iy = a9dc0(y, yBrk_.data() + s, e - s);
    return iy == -1 ? 0 : zoneId_[s + iy];
}

int M9Awb::aa03c(int bv, int zone) const {
    int p2;
    switch (zone) {
        case 1: p2 = 0; break;
        case 3: p2 = 1; break;
        case 6: p2 = 2; break;
        case 7: case 5: p2 = 3; break;
        case 8: p2 = 4; break;
        case 9: p2 = 5; break;
        default: p2 = 6; break;
    }
    int64_t row[8];
    for (int r = 0; r < 8; r++) row[r] = h16(0x60 + r * 14 + p2 * 2);
    const int64_t R5 = row[0], R2 = row[1], R3 = row[2], R7 = row[3], I0 = row[4], P0 = row[5], R4 = row[6], R6 = row[7];
    if (!(R2 < bv)) return 0;
    if (bv <= R3) return int(shr((bv - R2) * tdiv(R5, R3 - R2), 8));
    if (!(R7 < bv)) return int(shr(R5, 8));
    if (!(I0 < bv)) return int(shr(R5 - (bv - R7) * tdiv(R5, I0 - R7), 8));
    if (!(P0 < bv)) return 0;
    if (R4 < bv) return int(shr(R6, 8));
    return int(shr(R6 - (bv - P0) * tdiv(R6, R4 - P0), 8));
}

int M9Awb::aa768(int pct) const {
    const int64_t ymax = h16(0x0A), ymin = h16(0x0C), k = h16(0x0E);
    if (ymax <= ymin || k <= 0 || k > 99 || pct <= 0 || pct > 100) return 0;
    if (pct <= k) return int(floorDiv(pct * ymin, k));
    return int(ymin + shr(floorDiv(shl(ymax - ymin, 8), 100 - k) * (pct - k), 8));
}

Vec3 M9Awb::run(const double *blocks, int bv, int &ox, int &oy, const M9Body &body, double iso) const {
    int64_t r0, b0, r1, b1;
    refQ13(body, r0, b0, r1, b1);
    const int64_t sx = tdiv(shl(xHi_ - xLo_, 12), r0 - r1), sy = tdiv(shl(yHi_ - yLo_, 12), b0 - b1);
    const double loThr = (iso <= 0 || iso <= 640) ? 100 : (iso <= 1600 ? 300 : 500);

    bool valid[600];
    int nValid = 0;
    for (int i = 0; i < 600; i++) {
        const double *b = blocks + 3 * i;
        const double mn = std::min(b[0], std::min(b[1], b[2])), mx = std::max(b[0], std::max(b[1], b[2]));
        valid[i] = mn > loThr && mx <= 13499;
        nValid += valid[i];
    }
    if (nValid < 10) {
        nValid = 0;
        for (int i = 0; i < 600; i++) {
            const double *b = blocks + 3 * i;
            const double mn = std::min(b[0], std::min(b[1], b[2])), mx = std::max(b[0], std::max(b[1], b[2]));
            valid[i] = mn > 1 && mx < 16300;
            nValid += valid[i];
        }
    }
    if (nValid == 0) {
        preset(0, ox, oy);
        return gainAt(ox, oy, body);
    }

    int64_t xs[600], ys[600];
    int zid[600];
    int n = 0;
    for (int i = 0; i < 600; i++) {
        if (!valid[i]) continue;
        const double *b = blocks + 3 * i;
        const int64_t rq = int64_t(std::floor(b[0] / std::max(b[1], 1e-6) * 4096.0));
        const int64_t bq = int64_t(std::floor(b[2] / std::max(b[1], 1e-6) * 4096.0));
        xs[n] = xLo_ + shr((rq - r1) * sx, 12);
        ys[n] = yLo_ + shr((bq - b1) * sy, 12);
        zid[n] = zone(xs[n], ys[n]);
        n++;
    }

    std::array<int64_t, 14> mx = cx_, my = cy_, cnt{};
    for (int z = 0; z < 14; z++) {
        int64_t c = 0, sxz = 0, syz = 0;
        for (int i = 0; i < n; i++)
            if (zid[i] == z) c++, sxz += xs[i], syz += ys[i];
        cnt[z] = c;
        if (z == 9 || c == 0) continue;
        const int64_t xm = tdiv(sxz, c), ym = tdiv(syz, c);
        if (c <= 10) {
            mx[z] = tdiv((10 - c) * mx[z] + c * xm, 10);
            my[z] = tdiv((10 - c) * my[z] + c * ym, 10);
        } else {
            mx[z] = xm, my[z] = ym;
        }
    }

    static constexpr int kZs[12] = {1, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13};
    int64_t tot = 0;
    for (int z : kZs) tot += cnt[z];
    int64_t pct[14] = {}, w[14] = {}, fw[14] = {};
    for (int z : kZs) pct[z] = tot ? floorDiv(cnt[z] * 100, tot) : 0;
    for (int z : {1, 3, 6, 7, 8, 9, 10, 5}) fw[z] = aa03c(bv, z);
    for (int z : kZs) w[z] = aa768(int(pct[z]));

    int64_t inh[14] = {};
    {
        const int64_t z1 = w[1], z3 = w[3], z4 = w[4], z6 = w[6], z7 = w[7], z8 = w[8], z9 = w[9], z10 = w[10], z11 = w[11], z12 = w[12], z13 = w[13];
        inh[7] = z4 - z13 - shr(z10 + z9 + z1 + z3 + z11, 1) - z12;
        inh[3] = -shr(z4, 1) - shl(z8, 1) - z7 + z12 - 3 * (z9 + z10 + z11);
        inh[8] = shr(z6, 1) + 2 * z4 - z1 - z3 + 2 * z11 - z12 - z13 + shr(z7, 2);
        inh[6] = -z10;
        inh[1] = -z4 - shl(z8 + z10, 1) - shl(z9, 2) + z13 - z7 - 3 * z11;
        inh[10] = -z4 - shr(z6, 1) - z7 - z1 - z12 - z13 - 2 * (z3 + z11);
        inh[9] = -z4 - 5 * (z1 + z3 + z12 + z13);
        inh[5] = shr(z3, 1) + shr(z7, 1) + shr(z12, 1) - z8 - 4 * (z9 + z10 + z11 + z13);
    }
    auto comb = [](int64_t wz, int64_t ih, int64_t fz) -> int64_t {
        const int64_t s = wz + ih;
        return std::max<int64_t>(0, (s <= 0 && fz > 0) ? s + shr(fz, 1) : s + fz);
    };
    int64_t ws = 0, sumX = 0, sumY = 0;
    for (int z : {7, 3, 9, 8, 6, 1, 10, 5}) {
        const int64_t W = comb(w[z], inh[z], fw[z]);
        ws += W, sumX += W * mx[z], sumY += W * my[z];
    }
    const int64_t fx = ws ? tdiv(sumX, ws) : mx[6], fy = ws ? tdiv(sumY, ws) : my[6];

    const int64_t cnt0 = cnt[0];
    const int64_t pct0 = (tot + cnt0) ? floorDiv(100 * cnt0, tot + cnt0) : 100;
    const int64_t loT = h16(0x1D8), hiT = h16(0x1DA), maxW = h16(0x1D6);
    int64_t bw;
    if (pct0 < loT) bw = 0;
    else if (pct0 < hiT) bw = shr((pct0 - loT) * floorDiv(shl(maxW, 8), std::max<int64_t>(1, hiT - loT)), 8);
    else bw = maxW;
    int64_t bx = fx, by = fy;
    if (cnt0) {
        bx = std::max(fx - 90, std::min(fx + 90, tdiv((100 - bw) * fx + bw * mx[0], 100)));
        by = std::max(fy - 50, std::min(fy + 50, tdiv((100 - bw) * fy + bw * my[0], 100)));
    }

    int64_t x = bx, y = by;
    const int64_t xl = h16(0x1DC), yl = h16(0x1DE), xmid = h16(0x1E0), ymid = h16(0x1E2), xr = h16(0x1E4), yr = h16(0x1E6);
    if (x <= xmid) {
        if (y <= ymid) {
            x = xmid, y = ymid;
        } else if (xmid - xl) {
            const int64_t yLim = ymid + shr(floorDiv(shl(yl - ymid, 6), xl - xmid) * (x - xmid), 6);
            if (y >= yLim && yl - ymid) x = xmid + tdiv((y - ymid) * (xl - xmid), yl - ymid);
        }
    } else if (y <= ymid && xr - xmid) {
        const int64_t yLim = ymid + shr(floorDiv(shl(yr - ymid, 6), xr - xmid) * (x - xmid), 6);
        if (y <= yLim) y = yLim;
    }
    ox = int(x), oy = int(y);
    return gainAt(double(x), double(y), body);
}

void m9Lattice(int h, int w, int ys[19], int xs[29], int xbs[29], int &wy, int &wx) {
    const double sy = h / 1736.0, sx = w / 2608.0;
    wy = std::max(1, int(std::nearbyint(4 * sy)));
    wx = std::max(1, int(std::nearbyint(4 * sx)));
    for (int i = 1; i <= 19; i++) ys[i - 1] = std::max(0, std::min(h - wy, int(std::nearbyint((-17 + 87 * i) * sy))));
    for (int j = 1; j <= 29; j++) {
        xs[j - 1] = std::max(0, std::min(w - wx, int(std::nearbyint((-15 + 87 * j) * sx))));
        xbs[j - 1] = std::max(0, std::min(w - wx, int(std::nearbyint((-16 + 87 * j) * sx))));
    }
}

M9Result m9Auto(const Profile &src, const Profile &m9, const M9Awb &awb, const float *rg, const float *bp, const Vec3 &scene, double k, int bv,
                bool useHsm, const M9Body &body, double iso, int hsmRounds) {
    M9Result r;
    std::vector<double> blocks(600 * 3, 0.0);
    const Bridge bridge(src, m9, scene, k, useHsm, hsmRounds);
    for (int i = 0; i < 19; i++)
        for (int j = 0; j < 29; j++) {
            const int w = i * 29 + j, b = ((i + 1) * 30 + (j + 1)) * 3;
            const Vec3 a = bridge({rg[3 * w], rg[3 * w + 1], rg[3 * w + 2]});
            const Vec3 c = bridge({bp[3 * w], bp[3 * w + 1], bp[3 * w + 2]});
            blocks[b] = a[0] * 16383.0, blocks[b + 1] = a[1] * 16383.0, blocks[b + 2] = c[2] * 16383.0;
        }
    r.gain = awb.run(blocks.data(), bv, r.x, r.y, body, iso);
    r.white = scene;
    return r;
}

M9Result m9Preset(const Profile &src, const M9Awb &awb, const Vec3 &srcNeutral, int preset, const M9Body &body) {
    M9Result r;
    awb.preset(preset, r.x, r.y);
    r.gain = awb.gainAt(r.x, r.y, body);
    r.white = src.whiteOfNeutral(srcNeutral);
    return r;
}

M9Result m9Kelvin(const Profile &src, const M9Awb &awb, const Vec3 &srcNeutral, double kelvin, const M9Body &body) {
    M9Result r;
    awb.kelvin(kelvin, r.x, r.y);
    r.gain = awb.gainAt(r.x, r.y, body);
    r.white = src.whiteOfNeutral(srcNeutral);
    return r;
}

M9Result m9Camera(const Profile &src, const Profile &m9, const M9Awb &awb, const Vec3 &srcNeutral, const M9Body &body) {
    M9Result r;
    r.white = src.whiteOfNeutral(srcNeutral);
    const Vec3 n = m9.neutralOfWhite(r.white);
    r.gain = {1.0 / n[0], 1.0 / n[1], 1.0 / n[2]};
    double x, y;
    awb.planeOfGain(r.gain, x, y, body);
    r.x = int(std::nearbyint(x)), r.y = int(std::nearbyint(y));
    return r;
}

// ---------------------------------------------------------------- M10-R
Mat3 m10rCc0(const M10rFirmware &fw, const Vec3 &whiteFw, double cctFw) {
    const double g = std::min(std::max((1.0 / cctFw - 1.0 / fw.tHt) / (1.0 / fw.tLt - 1.0 / fw.tHt), 0.0), 1.0);
    Mat3 ab;
    for (int i = 0; i < 9; i++) ab[i] = g * fw.cmLt[i] + (1.0 - g) * fw.cmHt[i];
    const Vec3 camW = xform(ab, whiteFw);
    const Mat3 ca = cat(kD50, whiteFw);
    return mul(mul(fw.xyzToPro, inv(mul(ab, ca))), diag(camW[0] / camW[1], 1.0, camW[2] / camW[1]));
}

M10rResult m10rWb(const Profile &src, const Profile &adobe, const M10rFirmware &fw, const Vec3 &srcNeutral, double cct, double duv) {
    Profile fwp;
    fwp.cm1 = fw.cmLt, fwp.cm2 = fw.cmHt, fwp.t1 = fw.tLt, fwp.t2 = fw.tHt;
    M10rResult r;
    if (cct <= 0) {
        r.whiteScene = src.whiteOfNeutral(srcNeutral, &r.cctScene);
        const Vec3 n = adobe.neutralOfWhite(r.whiteScene);
        r.gain = {1.0 / n[0], 1.0 / n[1], 1.0 / n[2]};
        r.whiteFw = fwp.whiteOfNeutral(n, &r.cctFw);
    } else {
        r.whiteFw = whiteFromCctDuv(cct, duv);
        const Vec3 n = fwp.neutralOfWhite(r.whiteFw, &r.cctFw);
        r.gain = {1.0 / n[0], 1.0 / n[1], 1.0 / n[2]};
        // The bridge takes the scene light, estimated by the source's as-shot white; a set CCT only chooses gain and CC0.
        r.whiteScene = src.whiteOfNeutral(srcNeutral, &r.cctScene);
    }
    r.cc0 = m10rCc0(fw, r.whiteFw, r.cctFw);
    return r;
}

// ---------------------------------------------------------------- M240
namespace {
int64_t truncDiv(int64_t a, int64_t b) { return b == 0 ? 0 : a / b; }   // C++ division truncates toward zero, as the FR-V sdiv
int toS16(int64_t v) { return int(int16_t(uint16_t(v & 0xFFFF))); }
int f32ToI32(double v) { return std::isfinite(v) ? int(v) : 0; }
constexpr int kBvCurveColumn[15] = {0, 0, 1, 0, 2, 3, 0, 4, 0, 6, 5, 5, 5, 5, 5};   // cluster 1 .. 14 -> BV curve column
constexpr int kCentroid[11] = {1, 2, 4, 5, 7, 9, 10, 11, 12, 13, 14};
}  // namespace

bool M240Awb::load(const std::vector<uint8_t> &b) {
    size_t at = 8;
    if (b.size() < 8 || std::memcmp(b.data(), "M240AWB1", 8) != 0) return false;
    auto take = [&](void *dst, size_t n) {
        if (at + n > b.size()) return false;
        std::memcpy(dst, b.data() + at, n);
        at += n;
        return true;
    };
    int32_t nx = 0, ny = 0;
    bool ok = take(axis_, 8) && take(pct_, 6) && take(defX_, 32) && take(defY_, 32) && take(bvCurves_, 112) && take(presets_, 32) &&
              take(kelvin_, 256) && take(z0_, 6) && take(locus_, 14) && take(thresh_, 12) && take(calib_, 16) && take(&nx, 4) && nx > 0 && nx < 4096;
    if (!ok) return false;
    xBounds_.resize(size_t(nx)), ptr_.resize(size_t(nx) + 1);
    ok = take(xBounds_.data(), 4 * size_t(nx)) && take(ptr_.data(), 4 * (size_t(nx) + 1)) && take(&ny, 4) && ny > 0 && ny == ptr_.back();
    if (!ok) return false;
    yBounds_.resize(size_t(ny)), zones_.resize(size_t(ny));
    return take(yBounds_.data(), 4 * size_t(ny)) && take(zones_.data(), 4 * size_t(ny)) && at == b.size();
}

int M240Awb::zone(int x, int y) const {
    // DSP 0xd24970: the index of the first bound above the value, -1 outside; 0xd248a0: the jagged 2-D table.
    auto search = [](int v, const int32_t *arr, int n) {
        if (v < 0 || n <= 0 || v >= arr[n - 1]) return -1;
        int lo = 0, hi = n - 1;
        while (lo <= hi) {
            const int mid = (lo + hi) >> 1;
            if (arr[mid] <= v) lo = mid + 1; else hi = mid - 1;
        }
        return lo;
    };
    const int ix = search(x, xBounds_.data(), int(xBounds_.size()));
    if (ix == -1) return 0;
    const int s = ptr_[size_t(ix)], e = ptr_[size_t(ix) + 1];
    const int iy = search(y, yBounds_.data() + s, e - s);
    return iy == -1 ? 0 : (zones_[size_t(s + iy)] & 0xFF);
}

int M240Awb::bvWeight(int bv, int cluster) const {
    const int k = kBvCurveColumn[cluster];
    const int64_t w0 = bvCurves_[0][k], t0 = bvCurves_[1][k], t1 = bvCurves_[2][k], t2 = bvCurves_[3][k], t3 = bvCurves_[4][k],
                  t4 = bvCurves_[5][k], t5 = bvCurves_[6][k], w1 = bvCurves_[7][k];
    if (bv <= t0) return 0;
    if (bv < t1) return toS16(truncDiv((bv - t0) * w0, t1 - t0)) >> 8;
    if (bv <= t2) return toS16(w0) >> 8;
    if (bv <= t3) return toS16(w0 - (bv - t2) * truncDiv(w0, t3 - t2)) >> 8;   // divides before it multiplies
    if (bv <= t4) return 0;
    if (bv <= t5) return toS16(truncDiv((bv - t4) * w1, t5 - t4)) >> 8;
    return toS16(w1) >> 8;
}

int M240Awb::pctWeight(int pct) const {
    const int64_t hi = pct_[0], lo = pct_[1], th = pct_[2];
    if (hi <= lo) return 0;
    if (pct <= th) return std::max(0, toS16(truncDiv(pct * lo, th)));
    if (pct <= 100) return std::max(0, toS16(lo + (((pct - th) * truncDiv((hi - lo) << 8, 100 - th)) >> 8)));
    return 0;
}

void M240Awb::gainsAt(int xc, int yc, int g[3]) const {
    const int64_t R0 = calib_[0], Gr0 = calib_[1], Gb0 = calib_[2], B0 = calib_[3], R1 = calib_[4], Gr1 = calib_[5], Gb1 = calib_[6], B1 = calib_[7];
    const int64_t x0 = axis_[0], x1 = axis_[1], y0 = axis_[2], y1 = axis_[3];
    const int64_t g0 = Gr0 + Gb0, g1 = Gr1 + Gb1;
    const int64_t r0 = truncDiv(R0 << 13, g0), b0 = truncDiv(B0 << 13, g0), r1 = truncDiv(R1 << 13, g1), b1 = truncDiv(B1 << 13, g1);
    const int64_t sxg = x0 != x1 ? truncDiv((r0 - r1) * 4, x0 - x1) : 0, syg = y0 != y1 ? truncDiv((b0 - b1) * 4, y0 - y1) : 0;
    const int64_t rx = ((xc - x1) * sxg + r1 * 4) >> 6, by = ((yc - y1) * syg + b1 * 4) >> 6;
    g[0] = rx <= 0 ? 0 : int(std::min<int64_t>(2000, 0x10000 / rx));
    g[1] = 256;
    g[2] = by <= 0 ? 0 : int(std::min<int64_t>(2000, 0x10000 / by));
}

void M240Awb::preset(int index, int &x, int &y) const {
    index = std::min(std::max(index, 0), 7);
    x = presets_[index][0], y = presets_[index][1];
}

void M240Awb::kelvin(double k, int &x, int &y) const {
    int i = 0;
    double t = 0.0;
    interpolateKelvin(k, i, t);
    x = int(std::nearbyint(kelvin_[i][0] + (kelvin_[i + 1][0] - kelvin_[i][0]) * t));
    y = int(std::nearbyint(kelvin_[i][1] + (kelvin_[i + 1][1] - kelvin_[i][1]) * t));
}

void M240Awb::run(const uint32_t *blocks, int bv, int gains[3], int &ox, int &oy) const {
    const int64_t R0 = calib_[0], Gr0 = calib_[1], Gb0 = calib_[2], B0 = calib_[3], R1 = calib_[4], Gr1 = calib_[5], Gb1 = calib_[6], B1 = calib_[7];
    const int64_t x0 = axis_[0], x1 = axis_[1], y0 = axis_[2], y1 = axis_[3];
    const int64_t loTh = thresh_[0], hiTh = thresh_[1];
    const int64_t g0 = Gr0 + Gb0, g1 = Gr1 + Gb1;
    const int64_t r0 = truncDiv(R0 << 13, g0), b0 = truncDiv(B0 << 13, g0), r1 = truncDiv(R1 << 13, g1), b1 = truncDiv(B1 << 13, g1);
    const int64_t sx = r0 != r1 ? truncDiv((x0 - x1) << 12, r0 - r1) : 0, sy = b0 != b1 ? truncDiv((y0 - y1) << 12, b0 - b1) : 0;
    constexpr int kShift = 4;   // ISO 200: 8 x 8 blocks, 16 samples per channel

    // 0xd24090 .. 0xd248a0: block gate, plane point and cluster.
    int64_t accX[16] = {}, accY[16] = {}, accN[16] = {};
    for (int b = 0; b < 900; b++) {
        int64_t v[4];
        for (int c = 0; c < 4; c++) v[c] = std::max<int64_t>(1, ((int64_t(blocks[4 * b + c]) << 2) & 0xFFFFFFFF) >> kShift);
        if (v[0] < loTh || v[1] < loTh || v[2] < loTh || v[3] < loTh) continue;
        if (v[0] > hiTh || v[1] > hiTh || v[2] > hiTh || v[3] > hiTh) continue;
        int64_t G = v[1] + v[2];
        if (G <= 0) G = 10;
        const int64_t rb = truncDiv(v[0] << 13, G), bb = truncDiv(v[3] << 13, G);
        const int x = toS16((((rb - r1) * sx) >> 12) + x1), y = toS16((((bb - b1) * sy) >> 12) + y1);
        const int z = zone(x, y);
        int idx;
        if (z >= 1 && z <= 15) idx = z;
        else if (z == 0 || (z >= 16 && z <= 19)) idx = 0;
        else continue;
        accX[idx] += x, accY[idx] += y, accN[idx]++;
    }

    // 0xd24ee0 / 0xd254d0: cluster means, 3 : 1 with the priors.
    int64_t meanX[16], meanY[16];
    for (int k = 0; k < 16; k++) {
        const int64_t n = accN[k], dx = defX_[k], dy = defY_[k];
        if (n < 10 || k == 2 || k == 5) meanX[k] = dx, meanY[k] = dy;
        else if (k == 0) meanX[k] = truncDiv(accX[k], n), meanY[k] = truncDiv(accY[k], n);
        else meanX[k] = truncDiv(3 * dx + truncDiv(accX[k], n), 4), meanY[k] = truncDiv(3 * dy + truncDiv(accY[k], n), 4);
    }
    int64_t tot = 0;
    for (int64_t n : accN) tot += n;
    int pct[16];
    for (int k = 0; k < 16; k++) pct[k] = tot > 0 ? int(truncDiv(accN[k] * 100, tot)) : 0;
    int pw[16] = {};
    for (int k = 1; k < 16; k++) pw[k] = pctWeight(pct[k]) * ((k == 4 || k == 5) ? 2 : 1);
    int bw[16] = {};
    for (int k : {1, 2, 4, 5, 7, 9, 11}) bw[k] = bvWeight(bv, k);

    // 0xd25860: suppression of the daylight / shade clusters and of small clusters, in the DSP's float32 / float64 precision.
    const int p123 = pct[1] + pct[2] + pct[3];
    int inh1 = 0, inh2 = 0, inh7 = 0, inh9 = 0, inhC[5] = {};
    if (p123 > 0 && p123 <= 10) {
        const float div = 1.0f / (0.1f * float(p123));
        inh1 = f32ToI32(double(float(-bw[1]) * div) * 0.9);
        inh2 = f32ToI32(double(float(-bw[2]) * div) * 0.9);
    }
    if (p123 > 30) {
        inh7 = -(bw[7] + pw[7]);
        inh9 = -(bw[9] + pw[9]);
        for (int i = 0; i < 5; i++) inhC[i] = -(bw[11] + pw[10 + i]);
    } else if (p123 >= 20) {
        const double scale = double(float(float(p123 - 10) * 0.05f));
        inh7 = f32ToI32(-(bw[7] + pw[7]) * scale);
        inh9 = f32ToI32(-(bw[9] + pw[9]) * scale);
        for (int i = 0; i < 5; i++) inhC[i] = f32ToI32(-(bw[11] + pw[10 + i]) * scale);
    } else {
        if (pct[7] > 0 && pct[7] < 8) inh7 = f32ToI32(double(float(-bw[7]) * (1.0f / (0.125f * float(pct[7])))));
        if (pct[9] > 0 && pct[9] < 8) inh9 = f32ToI32(double(float(-bw[9]) * (1.0f / (0.125f * float(pct[9])))));
        const float inv15 = float(1.0 / 15.0);
        for (int i = 0; i < 5; i++)
            if (pct[10 + i] > 0 && pct[10 + i] < 15) inhC[i] = f32ToI32(double(float(-bw[11]) * (1.0f / (inv15 * float(pct[10 + i])))));
    }
    // 0xd25dd0 / 0xd25f90: net weights clipped at 0 and the weighted centroid.
    const int64_t ws[11] = {
        std::max(0, bw[1] + pw[1] + inh1), std::max(0, bw[2] + pw[2] + inh2), std::max(0, bw[4] + pw[4]), std::max(0, bw[5] + pw[5]),
        std::max(0, bw[7] + pw[7] + inh7), std::max(0, bw[9] + pw[9] + inh9),
        std::max(0, bw[11] + pw[10] + inhC[0]), std::max(0, bw[11] + pw[11] + inhC[1]), std::max(0, bw[11] + pw[12] + inhC[2]),
        std::max(0, bw[11] + pw[13] + inhC[3]), std::max(0, bw[11] + pw[14] + inhC[4]),
    };
    int64_t sw = 0, sxw = 0, syw = 0;
    for (int i = 0; i < 11; i++) sw += ws[i], sxw += ws[i] * meanX[kCentroid[i]], syw += ws[i] * meanY[kCentroid[i]];
    int64_t xa, ya;
    if (tot == 0) xa = defX_[1], ya = defY_[1];
    else if (sw <= 2) xa = truncDiv(meanX[0] + defX_[1], 2), ya = truncDiv(meanY[0] + defY_[1], 2);
    else xa = truncDiv(sxw, sw), ya = truncDiv(syw, sw);

    // 0xd26240: the grey-point share; 0xd26420: the locus clamp.
    const int64_t pct0 = (accN[0] > 0 && accN[0] + tot > 0) ? truncDiv(accN[0] * 100, accN[0] + tot) : 0;
    const int64_t w0max = z0_[0], zlo = z0_[1], zhi = z0_[2];
    const int64_t w0 = pct0 < zlo ? 0 : pct0 > zhi ? w0max : ((pct0 - zlo) * truncDiv(w0max << 8, zhi - zlo)) >> 8;
    const int64_t xf = truncDiv(xa * (100 - w0) + meanX[0] * w0, 100), yf = truncDiv(ya * (100 - w0) + meanY[0] * w0, 100);
    const int64_t pA = locus_[0], pB = locus_[1], pC = locus_[2], pD = locus_[3], pE = locus_[4], pF = locus_[5];
    int64_t xc = xf, yc = yf;
    if (xf <= pC && yf <= pD) {
        xc = (pC - xf) > 60 ? xf + 60 : pC;
        yc = (pD - yf) > 30 ? yf + 30 : pD;
    } else if (xf <= pC && yf > pD) {
        const int64_t dx = pA - pC, dy = pB - pD;
        const int64_t slope = dx ? truncDiv(dy << 6, dx) : 0;
        const int64_t yLim = (((xf - pC) * slope) >> 6) + pD;
        if (!(yLim < yf)) xc = dy == 0 ? 0 : truncDiv((yf - pD) * dx, dy) + pC;
    } else if (xf > pC && yf <= pD) {
        const int64_t dx = pE - pC, dy = pF - pD;
        const int64_t slope = dx ? truncDiv(dy << 6, dx) : 0;
        const int64_t yLim = (((xf - pC) * slope) >> 6) + pD;
        if (!(yLim < yf)) yc = yLim;
    }
    ox = int(xc), oy = int(yc);
    gainsAt(ox, oy, gains);
}

void m240Lattice(int h, int w, int ys[30], int xs[30], int &wy, int &wx) {
    const double sy = h / 2000.0, sx = w / 2992.0;
    wy = std::max(1, int(std::nearbyint(8 * sy)));
    wx = std::max(1, int(std::nearbyint(8 * sx)));
    for (int i = 0; i < 30; i++) {
        ys[i] = std::max(0, std::min(h - wy, int(std::nearbyint((183 + 56 * i) * sy))));
        xs[i] = std::max(0, std::min(w - wx, int(std::nearbyint((128 + 94 * i) * sx))));
    }
}

M240AwbResult m240Auto(const Profile &src, const Profile &m240, const M240Awb &awb, const float *rgb, const Vec3 &scene, double k, int bv,
                       int hsmRounds) {
    constexpr double kWhiteLevel = 15000.0, kRawMax = 16383.0;
    M240AwbResult r;
    std::vector<uint32_t> blocks(900 * 4);
    const Bridge bridge(src, m240, scene, k, true, hsmRounds);
    for (int w = 0; w < 900; w++) {
        const Vec3 c = bridge({rgb[3 * w], rgb[3 * w + 1], rgb[3 * w + 2]});
        // The camera's statistic: the 8 x 8 window sum of raw counts >> 4, i.e. 4 x the window mean.
        uint32_t v[3];
        for (int ch = 0; ch < 3; ch++) v[ch] = uint32_t(int64_t(64.0 * std::floor(std::clamp(c[ch] * kWhiteLevel, 0.0, kRawMax))) >> 4);
        blocks[size_t(4 * w)] = v[0], blocks[size_t(4 * w + 1)] = v[1], blocks[size_t(4 * w + 2)] = v[1], blocks[size_t(4 * w + 3)] = v[2];
    }
    awb.run(blocks.data(), bv, r.gains, r.x, r.y);
    if (r.gains[0] > 0 && r.gains[2] > 0) r.neutral = {256.0 / r.gains[0], 1.0, 256.0 / r.gains[2]};
    r.white = scene;
    return r;
}

M240Result m240Wb(const Profile &src, const Profile &adobe, const Vec3 &srcNeutral, double cct, double duv) {
    M240Result r;
    // The bridge takes the scene light, estimated by the source's as-shot white; a set CCT only chooses the gain.
    r.whiteScene = src.whiteOfNeutral(srcNeutral, &r.cctScene);
    const Vec3 n = adobe.neutralOfWhite(cct <= 0 ? r.whiteScene : whiteFromCctDuv(cct, duv));
    r.gain = {1.0 / n[0], 1.0 / n[1], 1.0 / n[2]};
    return r;
}

namespace {
M240Result m240GainAtPoint(const Profile &src, const M240Awb &awb, const Vec3 &srcNeutral, int x, int y) {
    M240Result r;
    r.whiteScene = src.whiteOfNeutral(srcNeutral, &r.cctScene);
    int g[3]{};
    awb.gainsAt(x, y, g);
    if (g[0] > 0 && g[2] > 0) r.gain = {g[0] / 256.0, 1.0, g[2] / 256.0};
    return r;
}
}  // namespace

M240Result m240Preset(const Profile &src, const M240Awb &awb, const Vec3 &srcNeutral, int preset) {
    int x = 0, y = 0;
    awb.preset(preset, x, y);
    return m240GainAtPoint(src, awb, srcNeutral, x, y);
}

M240Result m240Kelvin(const Profile &src, const M240Awb &awb, const Vec3 &srcNeutral, double kelvin) {
    int x = 0, y = 0;
    awb.kelvin(kelvin, x, y);
    return m240GainAtPoint(src, awb, srcNeutral, x, y);
}

// ---------------------------------------------------------------- M10-R AWB (CA9 40.26.35.51)
bool M10rAwb::load(const std::vector<uint8_t> &b) {
    size_t at = 8;
    if (b.size() != 40672 || std::memcmp(b.data(), "M10RAWB1", 8) != 0) return false;
    auto take = [&](void *dst, size_t n) {
        if (at + n > b.size()) return false;
        std::memcpy(dst, b.data() + at, n);
        at += n;
        return true;
    };
    zoneLut_.resize(200 * 200);
    const bool ok = take(axis_, 8) && take(pct_, 6) && take(bvDiff_, 12) && take(z1_, 6) &&
                    take(defX_, 34) && take(defY_, 34) && take(bvCurves_, 256) &&
                    take(presets_, 32) && take(kelvin_, 252) && take(thresh_, 8) && take(calib_, 16) &&
                    take(zoneLut_.data(), zoneLut_.size()) && at == b.size();
    if (!ok) return false;
    const int64_t gH = int64_t(calib_[1]) + calib_[2];
    const int64_t gL = int64_t(calib_[5]) + calib_[6];
    if (gH <= 0 || gL <= 0) return false;
    sb_ = int(tdiv(int64_t(calib_[3]) << 13, gH));
    r8_ = int(tdiv(int64_t(calib_[0]) << 13, gH));
    sl_ = int(tdiv(int64_t(calib_[7]) << 13, gL));
    r5_ = int(tdiv(int64_t(calib_[4]) << 13, gL));
    return sb_ != sl_ && r8_ != r5_;
}

void M10rAwb::gainsAt(int fx, int fy, int g[3]) const {
    const int64_t x0 = axis_[0], x1 = axis_[1], y0 = axis_[2], y1 = axis_[3];
    const int64_t dxg = x0 != x1 ? tdiv(int64_t(sb_ - sl_) << 2, x0 - x1) : 0;
    const int64_t dyg = y0 != y1 ? tdiv(int64_t(r8_ - r5_) << 2, y0 - y1) : 0;
    const int64_t rx = shr((int64_t(fx) - x1) * dxg + (int64_t(sl_) << 2), 6);
    const int64_t by = shr((int64_t(fy) - y1) * dyg + (int64_t(r5_) << 2), 6);
    g[0] = rx <= 0 ? 0 : int(std::min<int64_t>(2000, tdiv(0x10000, rx)));
    g[1] = 256;
    g[2] = by <= 0 ? 0 : int(std::min<int64_t>(2000, tdiv(0x10000, by)));
}

void M10rAwb::preset(int index, int &x, int &y) const {
    index = std::min(std::max(index, 0), 7);
    x = presets_[index][0], y = presets_[index][1];
}

void M10rAwb::kelvin(double k, int &x, int &y) const {
    int i = 0;
    double t = 0.0;
    interpolateKelvin(k, i, t);
    x = int(std::nearbyint(kelvin_[i][0] + (kelvin_[i + 1][0] - kelvin_[i][0]) * t));
    y = int(std::nearbyint(kelvin_[i][1] + (kelvin_[i + 1][1] - kelvin_[i][1]) * t));
}

int M10rAwb::bvWeight(int cid, int extBv) const {
    const int64_t wPos = bvCurves_[cid][0], b1 = bvCurves_[cid][1], b2 = bvCurves_[cid][2], b3 = bvCurves_[cid][3],
                  b4 = bvCurves_[cid][4], b5 = bvCurves_[cid][5], b6 = bvCurves_[cid][6], wNeg = bvCurves_[cid][7];
    int64_t r = 0;
    if (b1 >= extBv) r = 0;
    else if (extBv < b2) r = tdiv((extBv - b1) * wPos, b2 - b1);
    else if (extBv <= b3) r = wPos;
    else if (extBv <= b4) r = wPos + (b3 - extBv) * tdiv(wPos, b4 - b3);
    else if (extBv <= b5) r = 0;
    else if (extBv <= b6) r = tdiv((extBv - b5) * wNeg, b6 - b5);
    else r = wNeg;
    return int(shr(r, 8));
}

void M10rAwb::bvDiffWeights(int extBv, int &dwSmall, int &dwDiffNeg) const {
    const int64_t b1 = bvDiff_[0], b2 = bvDiff_[1], b3 = bvDiff_[2], b4 = bvDiff_[3], wPos = bvDiff_[4], wNeg = bvDiff_[5];
    const int diff = int(int16_t(uint16_t(extBv & 0xFFFF)));
    int64_t v = 0;
    if (b1 >= diff) v = wNeg;
    else if (diff < b2) v = tdiv((b1 - diff) * wNeg, b2 - b1) + wNeg;
    else if (b3 >= diff) v = 0;
    else if (diff >= b4) v = wPos;
    else v = tdiv((diff - b3) * wPos, b4 - b3);
    if (extBv < -80) v = 0;
    else if (extBv < 0) v = tdiv(extBv + 80, 80) * v;
    dwDiffNeg = v < 0 ? int(v) : 0;
    dwSmall = int(tdiv(-v, 25));
}

int M10rAwb::pctWeight(int p) const {
    if (pct_[0] <= pct_[1] || p > 100) return 0;
    int64_t v = 0;
    if (p <= pct_[2]) v = tdiv(int64_t(pct_[1]) * p, pct_[2]);
    else v = pct_[1] + shr((p - pct_[2]) * tdiv(int64_t(pct_[0] - pct_[1]) << 8, 100 - pct_[2]), 8);
    return int(std::max<int64_t>(0, v));
}

void M10rAwb::run(const uint16_t *rgb, int extBv, int gains[3], int &ox, int &oy, int mode) const {
    const int64_t lo = mode == 2 ? thresh_[2] : thresh_[0];
    const int64_t hi = mode == 2 ? thresh_[3] : thresh_[1];
    const int64_t x0 = axis_[0], x1 = axis_[1], y0 = axis_[2], y1 = axis_[3];
    const int64_t dx = tdiv((x0 - x1) << 12, sb_ - sl_);
    const int64_t dy = tdiv((y0 - y1) << 12, r8_ - r5_);

    int64_t accX[17] = {}, accY[17] = {}, accN[17] = {};
    for (int i = 0; i < 4096; i++) {
        const int64_t r = rgb[3 * i], g = rgb[3 * i + 1], b = rgb[3 * i + 2];
        if (r < lo || g < lo || b < lo || r > hi || g > hi || b > hi) continue;
        const int64_t gv = g * 2;
        const int64_t rq = gv != 0 ? (r << 13) / gv : 0;
        const int64_t bq = gv != 0 ? (b << 13) / gv : 0;
        const int64_t bx = x1 + shr((rq - sl_) * dx, 12);
        const int64_t by = y1 + shr((bq - r5_) * dy, 12);
        const int64_t ix = shr(bx * 0x6667, 17);
        const int64_t iy = shr(by * 0x6667, 17);
        const int z = (ix >= 0 && ix < 200 && iy >= 0 && iy < 200) ? zoneLut_[size_t(iy * 200 + ix)] : 1;
        const int s = (z >= 2 && z <= 16) ? z : 1;
        accX[s] += bx, accY[s] += by, accN[s]++;
    }

    int64_t meanX[17] = {}, meanY[17] = {};
    for (int k = 1; k <= 16; k++) {
        const int64_t mx = accN[k] > 9 ? tdiv(accX[k], accN[k]) : defX_[k];
        const int64_t my = accN[k] > 9 ? tdiv(accY[k], accN[k]) : defY_[k];
        if (k == 1) meanX[k] = mx, meanY[k] = my;
        else if (k == 5 || k == 6 || k == 9) meanX[k] = defX_[k], meanY[k] = defY_[k];
        else if (k == 11) meanX[k] = tdiv(mx + 3 * defX_[k], 4), meanY[k] = tdiv(my + 3 * defY_[k], 4);
        else if (k == 2) meanX[k] = tdiv(2 * mx + defX_[k], 3), meanY[k] = tdiv(2 * my + defY_[k], 3);
        else if (k == 3) meanX[k] = tdiv(2 * mx + 3 * defX_[k], 5), meanY[k] = tdiv(2 * my + 3 * defY_[k], 5);
        else meanX[k] = tdiv(mx + defX_[k], 2), meanY[k] = tdiv(my + defY_[k], 2);
    }

    int64_t tot = 0;
    for (int k = 1; k <= 16; k++) tot += accN[k];
    int pct[17] = {};
    if (tot > 0)
        for (int k = 1; k <= 16; k++) pct[k] = int(tdiv(accN[k] * 100, tot));

    const int fw2 = bvWeight(0, extBv), fw3 = bvWeight(1, extBv), fw5 = bvWeight(2, extBv), fw8 = bvWeight(4, extBv),
              fw9 = bvWeight(7, extBv), fw10 = bvWeight(6, extBv), fw11_16 = bvWeight(5, extBv);
    int dwSmall = 0, dwDiffNeg = 0;
    bvDiffWeights(extBv, dwSmall, dwDiffNeg);

    int pw[17] = {};
    for (int k = 2; k <= 16; k++) pw[k] = pctWeight(pct[k]) * ((k == 5 || k == 6) ? 2 : 1);

    const int lowSum = pct[2] + pct[3] + pct[4] + pct[5];
    int inh2 = 0, inh3 = 0, inh5 = 0, inh8 = 0, inh9 = 0, inh10 = 0, inh11_16[6] = {};
    if (lowSum <= 10) {
        const float t = 1.0f - float(lowSum) / 10.0f;
        inh5 = -int(float(fw5) * t);
        inh3 = int(double(float(-(fw3 + dwSmall)) * t) * 0.9);
        inh2 = int(double(float(-(fw2 + dwSmall)) * t) * 0.9);
    } else if (fw5 < 0) {
        inh5 = fw5;
    }

    if (lowSum > 30) {
        inh8 = -(fw8 + pw[8]);
        inh9 = -(fw9 + pw[9]);
        inh10 = -(fw10 + pw[10]);
        for (int i = 0; i < 6; i++) {
            const int d = (11 + i != 14) ? dwDiffNeg : 0;
            inh11_16[i] = -(fw11_16 + pw[11 + i] + d);
        }
    } else if (lowSum >= 20) {
        const float f = (float(lowSum) - 10.0f) / 20.0f;
        inh8 = int(float(-(fw8 + pw[8])) * f);
        inh9 = int(float(-(fw9 + pw[9])) * f);
        inh10 = int(float(-(fw10 + pw[10])) * f);
        for (int i = 0; i < 6; i++) {
            const int d = (11 + i != 14) ? dwDiffNeg : 0;
            inh11_16[i] = int(float(-(fw11_16 + pw[11 + i] + d)) * f);
        }
    } else {
        if (pct[8] < 8) inh8 = int(float(-fw8) * (1.0f - float(pct[8]) * 0.125f));
        if (pct[9] < 8) inh9 = int(float(-fw9) * (1.0f - float(pct[9]) * 0.125f));
        if (pct[10] < 8) inh10 = int(float(-fw10) * (1.0f - float(pct[10]) * 0.125f));
        for (int i = 0; i < 6; i++)
            if (pct[11 + i] < 15) inh11_16[i] = int(float(-fw11_16) * (1.0f - float(pct[11 + i]) / 15.0f));
    }
    auto clampInh = [](int &v) { if (v > 0) v = 0; };
    clampInh(inh2), clampInh(inh3), clampInh(inh5), clampInh(inh8), clampInh(inh9), clampInh(inh10);
    for (int &v : inh11_16) clampInh(v);

    const int kZones[12] = {2, 3, 5, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    const int64_t W[12] = {
        std::max(0, fw2 + pw[2] + inh2 + dwSmall),
        std::max(0, fw3 + pw[3] + inh3 + dwSmall),
        std::max(0, fw5 + pw[5] + inh5),
        std::max(0, fw8 + pw[8] + inh8),
        std::max(0, fw9 + pw[9] + inh9),
        std::max(0, fw10 + pw[10] + inh10),
        std::max(0, fw11_16 + pw[11] + inh11_16[0] + dwDiffNeg),
        std::max(0, fw11_16 + pw[12] + inh11_16[1] + dwDiffNeg),
        std::max(0, fw11_16 + pw[13] + inh11_16[2] + dwDiffNeg),
        std::max(0, fw11_16 + pw[14] + inh11_16[3]),
        std::max(0, fw11_16 + pw[15] + inh11_16[4] + dwDiffNeg),
        std::max(0, fw11_16 + pw[16] + inh11_16[5] + dwDiffNeg),
    };
    int64_t wsum = 0, sumX = 0, sumY = 0;
    for (int i = 0; i < 12; i++) wsum += W[i], sumX += meanX[kZones[i]] * W[i], sumY += meanY[kZones[i]] * W[i];
    const int64_t wx = (tot == 0 || wsum <= 2) ? defX_[2] : tdiv(sumX, wsum);
    const int64_t wy = (tot == 0 || wsum <= 2) ? defY_[2] : tdiv(sumY, wsum);

    const int64_t denom1 = tot + accN[1];
    const int64_t pct1 = (accN[1] != 0 && denom1 != 0) ? tdiv(accN[1] * 100, denom1) : 0;
    int64_t w1 = 0;
    if (pct1 < z1_[0]) w1 = 0;
    else if (pct1 > z1_[1]) w1 = z1_[2];
    else {
        const int64_t slope = z1_[1] != z1_[0] ? tdiv(int64_t(z1_[2]) << 8, z1_[1] - z1_[0]) : 0;
        w1 = shr((pct1 - z1_[0]) * slope, 8);
    }
    ox = int(tdiv(meanX[1] * w1 + wx * (100 - w1), 100));
    oy = int(tdiv(meanY[1] * w1 + wy * (100 - w1), 100));
    gainsAt(ox, oy, gains);
}

M10rResult m10rGainAtPoint(const Profile &src, const M10rFirmware &fw, const M10rAwb &awb, const Vec3 &srcNeutral, int x, int y) {
    M10rResult r;
    r.whiteScene = src.whiteOfNeutral(srcNeutral, &r.cctScene);
    int g[3]{};
    awb.gainsAt(x, y, g);
    if (g[0] > 0 && g[2] > 0) {
        r.gain = {g[0] / 256.0, 1.0, g[2] / 256.0};
        Profile fwp;
        fwp.cm1 = fw.cmLt, fwp.cm2 = fw.cmHt, fwp.t1 = fw.tLt, fwp.t2 = fw.tHt;
        r.whiteFw = fwp.whiteOfNeutral({256.0 / g[0], 1.0, 256.0 / g[2]}, &r.cctFw);
        r.cc0 = m10rCc0(fw, r.whiteFw, r.cctFw);
    }
    return r;
}

M10rResult m10rPreset(const Profile &src, const M10rFirmware &fw, const M10rAwb &awb, const Vec3 &srcNeutral, int preset) {
    int x = 0, y = 0;
    awb.preset(preset, x, y);
    return m10rGainAtPoint(src, fw, awb, srcNeutral, x, y);
}

M10rResult m10rKelvin(const Profile &src, const M10rFirmware &fw, const M10rAwb &awb, const Vec3 &srcNeutral, double kelvin) {
    int x = 0, y = 0;
    awb.kelvin(kelvin, x, y);
    return m10rGainAtPoint(src, fw, awb, srcNeutral, x, y);
}

void m10rLattice(int h, int w, int ys[64], int xs[64], int &wy, int &wx) {
    wy = std::max(1, h / 64);
    wx = std::max(1, w / 64);
    for (int i = 0; i < 64; i++) {
        ys[i] = std::max(0, std::min(h - wy, (i * h) / 64));
        xs[i] = std::max(0, std::min(w - wx, (i * w) / 64));
    }
}

M10rAwbResult m10rAuto(const Profile &src, const Profile &m10r, const M10rFirmware &fw, const M10rAwb &awb, const float *rgb,
                       const Vec3 &scene, double k, int bv, int hsmRounds) {
    constexpr double kWhiteLevel = 15000.0, kRawMax = 16383.0;
    M10rAwbResult r;
    std::vector<uint16_t> blocks(4096 * 3);
    const Bridge bridge(src, m10r, scene, k, true, hsmRounds);
    for (int w = 0; w < 4096; w++) {
        const Vec3 c = bridge({rgb[3 * w], rgb[3 * w + 1], rgb[3 * w + 2]});
        for (int ch = 0; ch < 3; ch++)
            blocks[size_t(3 * w + ch)] = uint16_t(std::clamp(std::nearbyint(c[ch] * kWhiteLevel), 0.0, kRawMax));
    }
    awb.run(blocks.data(), bv + 256, r.gains, r.x, r.y, 1);
    if (r.gains[0] > 0 && r.gains[2] > 0) {
        r.neutral = {256.0 / r.gains[0], 1.0, 256.0 / r.gains[2]};
        Profile fwp;
        fwp.cm1 = fw.cmLt, fwp.cm2 = fw.cmHt, fwp.t1 = fw.tLt, fwp.t2 = fw.tHt;
        double cctFw = 0;
        r.white = fwp.whiteOfNeutral(r.neutral, &cctFw);
        r.cc0 = m10rCc0(fw, r.white, cctFw);
    }
    return r;
}

}  // namespace leicawb
