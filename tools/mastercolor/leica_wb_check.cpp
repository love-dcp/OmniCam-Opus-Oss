// Checks app/src/main/cpp/leica_wb.cpp against cases dumped from AnyCam and times it (host or Android shell).
//   leica_wb_check <case dir> [repeat]
// Case file (little endian): "LWBCASE1", source / M9 / M10-R Adobe profiles, M10-R firmware matrices, M240 Adobe profile,
// awb_p3.bin, source neutral, k, bv, iso, 551 R/G and 551 B window means, then AnyCam's answers.
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <string>
#include <vector>

#include "../../app/src/main/cpp/leica_wb.h"

using namespace leicawb;

struct Reader {
    std::vector<uint8_t> b;
    size_t at = 0;
    bool ok = true;
    template <typename T> T get() {
        T v{};
        if (at + sizeof(T) > b.size()) { ok = false; return v; }
        std::memcpy(&v, b.data() + at, sizeof(T));
        at += sizeof(T);
        return v;
    }
    Mat3 mat() { Mat3 m; for (double &x : m) x = get<double>(); return m; }
    Vec3 vec() { Vec3 v; for (double &x : v) x = get<double>(); return v; }
    void floats(std::vector<float> &out, size_t n) { out.resize(n); for (float &x : out) x = get<float>(); }
    Profile profile() {
        Profile p;
        p.cm1 = mat(), p.cm2 = mat();
        p.hasFm = get<int32_t>() != 0;
        p.fm1 = mat(), p.fm2 = mat();
        p.t1 = get<double>(), p.t2 = get<double>();
        p.hd = get<int32_t>(), p.sd = get<int32_t>();
        p.hsmSrgb = get<int32_t>() != 0;
        if (p.hd > 0) floats(p.hs1, size_t(p.hd) * p.sd * 3), floats(p.hs2, size_t(p.hd) * p.sd * 3);
        return p;
    }
};

static double mired(const Vec3 &a, const Vec3 &b) {
    double ca, cb, d;
    cctDuv(a, ca, d);
    cctDuv(b, cb, d);
    return std::fabs(1e6 / ca - 1e6 / cb);
}
static double relMax(const Vec3 &a, const Vec3 &b) {
    double m = 0;
    for (int i = 0; i < 3; i++) m = std::max(m, std::fabs(a[i] - b[i]) / std::max(std::fabs(b[i]), 1e-12));
    return m;
}

template <typename F> static double timeUs(int repeat, F &&f) {
    auto t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < repeat; i++) f();
    return std::chrono::duration<double, std::micro>(std::chrono::steady_clock::now() - t0).count() / repeat;
}

int main(int argc, char **argv) {
    if (argc < 2) { std::fprintf(stderr, "usage: leica_wb_check <case dir> [repeat]\n"); return 2; }
    const int repeat = argc > 2 ? std::atoi(argv[2]) : 20;
    std::vector<std::string> files;
    for (const auto &e : std::filesystem::directory_iterator(argv[1]))
        if (e.path().extension() == ".bin") files.push_back(e.path().string());
    std::sort(files.begin(), files.end());
    int n = 0, m9Exact = 0, m9Within1 = 0, fails = 0, r4Same = 0;
    double worstMired = 0, worstRel = 0;
    double tAuto24 = 0, tAuto4 = 0, tPreset = 0, tCamera = 0, tM10r = 0, tM240 = 0;
    for (const std::string &f : files) {
        Reader r;
        if (FILE *fp = std::fopen(f.c_str(), "rb")) {
            std::fseek(fp, 0, SEEK_END);
            r.b.resize(size_t(std::ftell(fp)));
            std::fseek(fp, 0, SEEK_SET);
            if (std::fread(r.b.data(), 1, r.b.size(), fp) != r.b.size()) r.ok = false;
            std::fclose(fp);
        }
        if (r.b.size() < 8 || std::memcmp(r.b.data(), "LWBCASE1", 8) != 0) { std::fprintf(stderr, "%s: not a case\n", f.c_str()); return 2; }
        r.at = 8;
        const Profile src = r.profile(), m9 = r.profile(), m10r = r.profile();
        M10rFirmware fw;
        fw.cmLt = r.mat(), fw.cmHt = r.mat(), fw.xyzToPro = r.mat();
        fw.tLt = r.get<double>(), fw.tHt = r.get<double>();
        const Profile m240 = r.profile();
        std::vector<uint8_t> p3(size_t(r.get<int32_t>()));
        for (uint8_t &c : p3) c = r.get<uint8_t>();
        const Vec3 neutral = r.vec();
        const double k = r.get<double>();
        const int bv = r.get<int32_t>();
        const double iso = r.get<double>();
        std::vector<float> rg, bp;
        r.floats(rg, 551 * 3), r.floats(bp, 551 * 3);
        auto m9exp = [&](int &x, int &y, Vec3 &w) { x = r.get<int32_t>(), y = r.get<int32_t>(), w = r.vec(); };
        int ax, ay, dx, dy, cx, cy, kx, ky;
        Vec3 aw, dw, cw, kw;
        m9exp(ax, ay, aw), m9exp(dx, dy, dw), m9exp(cx, cy, cw), m9exp(kx, ky, kw);
        Vec3 rgGain[2], tGain[2];
        double rgCctFw[2], rgCctScene[2], tCct[2];
        (void)tCct;
        Mat3 rgCc0[2];
        for (int i = 0; i < 2; i++) rgGain[i] = r.vec(), rgCctFw[i] = r.get<double>(), rgCctScene[i] = r.get<double>(), rgCc0[i] = r.mat();
        for (int i = 0; i < 2; i++) tGain[i] = r.vec(), tCct[i] = r.get<double>();
        if (!r.ok || r.at != r.b.size()) { std::fprintf(stderr, "%s: malformed\n", f.c_str()); return 2; }

        M9Awb awb;
        if (!awb.load(p3)) { std::fprintf(stderr, "%s: bad p3\n", f.c_str()); return 2; }
        // The bridge takes the scene light, the source's as-shot white; the firmware AWB runs once on it.
        const Vec3 scene = src.whiteOfNeutral(neutral);
        const M9Result a = m9Auto(src, m9, awb, rg.data(), bp.data(), scene, k, bv, true, kM9ReferenceBody, iso);
        const M9Result a4 = m9Auto(src, m9, awb, rg.data(), bp.data(), scene, k, bv, true, kM9ReferenceBody, iso, 4);
        const bool same4 = a4.x == a.x && a4.y == a.y;
        r4Same += same4;
        if (!same4) std::printf("    4-round differs: (%d,%d) vs (%d,%d)\n", a4.x, a4.y, a.x, a.y);
        const M9Result d = m9Preset(src, awb, neutral, 0);
        const M9Result c = m9Camera(src, m9, awb, neutral);
        const M9Result kk = m9Kelvin(src, awb, neutral, 3400);
        const M10rResult r0 = m10rWb(src, m10r, fw, neutral), r1 = m10rWb(src, m10r, fw, neutral, 4800, -0.001);
        const M240Result t0 = m240Wb(src, m240, neutral), t1 = m240Wb(src, m240, neutral, 5200, 0.002);

        const int ddx = a.x - ax, ddy = a.y - ay;
        const double am = mired(m9.whiteOfNeutral({1.0 / a.gain[0], 1.0 / a.gain[1], 1.0 / a.gain[2]}), aw);
        m9Exact += (ddx == 0 && ddy == 0);
        m9Within1 += (std::abs(ddx) <= 1 && std::abs(ddy) <= 1);
        worstMired = std::max(worstMired, am);
        double rel = 0;
        rel = std::max(rel, relMax(d.white, dw)), rel = std::max(rel, relMax(c.white, cw)), rel = std::max(rel, relMax(kk.white, kw));
        (void)scene;
        rel = std::max(rel, relMax(r0.gain, rgGain[0])), rel = std::max(rel, relMax(r1.gain, rgGain[1]));
        rel = std::max(rel, relMax(t0.gain, tGain[0])), rel = std::max(rel, relMax(t1.gain, tGain[1]));
        rel = std::max(rel, std::fabs(r0.cctFw - rgCctFw[0]) / rgCctFw[0]), rel = std::max(rel, std::fabs(r1.cctScene - rgCctScene[1]) / rgCctScene[1]);
        for (int i = 0; i < 9; i++) rel = std::max(rel, std::fabs(r0.cc0[i] - rgCc0[0][i]) / std::max(1e-9, std::fabs(rgCc0[0][i])));
        const bool presetsOk = d.x == dx && d.y == dy && c.x == cx && c.y == cy && kk.x == kx && kk.y == ky;
        worstRel = std::max(worstRel, rel);
        const bool bad = !presetsOk || rel > 1e-6 || std::abs(ddx) > 2 || std::abs(ddy) > 2;
        fails += bad;

        tAuto24 += timeUs(repeat, [&] { m9Auto(src, m9, awb, rg.data(), bp.data(), scene, k, bv, true, kM9ReferenceBody, iso, 24); });
        tAuto4 += timeUs(repeat, [&] { m9Auto(src, m9, awb, rg.data(), bp.data(), scene, k, bv, true, kM9ReferenceBody, iso, 4); });
        tPreset += timeUs(repeat, [&] { m9Preset(src, awb, neutral, 0); });
        tCamera += timeUs(repeat, [&] { m9Camera(src, m9, awb, neutral); });
        tM10r += timeUs(repeat, [&] { m10rWb(src, m10r, fw, neutral); });
        tM240 += timeUs(repeat, [&] { m240Wb(src, m240, neutral); });
        std::printf("%s %s auto (%d,%d) vs (%d,%d) %.2f mired, presets %s, rel %.1e\n", bad ? "BAD" : "ok ", std::filesystem::path(f).filename().string().c_str(),
                    a.x, a.y, ax, ay, am, presetsOk ? "=" : "DIFF", rel);
        n++;
    }
    std::printf("\n%d cases | M9 auto: %d exact, %d within +-1, worst %.2f mired | others worst rel %.1e | %d failing\n", n, m9Exact,
                m9Within1, worstMired, worstRel, fails);
    std::printf("4-round inverse = 24-round on %d / %d\n", r4Same, n);
    std::printf("mean time per call (us): m9 auto [24-round inverse] %.0f, [4-round] %.0f, m9 preset %.1f, "
                "m9 camera %.1f, m10r camera %.1f, m240 camera %.1f\n",
                tAuto24 / n, tAuto4 / n, tPreset / n, tCamera / n, tM10r / n, tM240 / n);
    return fails ? 1 : 0;
}
