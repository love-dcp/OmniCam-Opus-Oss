// Stage 1 self-test for leica_wb: pure math, no camera, no look files.
// Checks the properties the styles rely on:
//   - cctDuv / whiteFromCctDuv round trip on the Planckian locus
//   - applyHueSat2d / inverseHueSat2d round trip on a synthetic table
//   - the window lattices cover their frames and stay in range
#include <cmath>
#include <cstdio>
#include <vector>

#include "leica_wb.h"

using namespace leicawb;

static int failures = 0;

static void check(bool ok, const char *what, double a = 0, double b = 0) {
    if (!ok) {
        failures++;
        std::printf("FAIL %s (%.6f, %.6f)\n", what, a, b);
    } else {
        std::printf("ok   %s (%.6f, %.6f)\n", what, a, b);
    }
}

static void testPlanck() {
    for (double cct : {2856.0, 4000.0, 6504.0, 12000.0}) {
        Vec3 white = whiteFromCctDuv(cct, 0.0);
        double back = 0, duv = 0;
        cctDuv(white, back, duv);
        check(std::fabs(back - cct) / cct < 0.01, "cct round trip", back, cct);
        check(std::fabs(duv) < 0.005, "duv on the locus", duv, 0.0);
    }
    // Off-locus: a tinted white has to come back with a positive or negative Duv, not as a CCT shift alone.
    Vec3 tinted = whiteFromCctDuv(6504.0, 0.02);
    double cct = 0, duv = 0;
    cctDuv(tinted, cct, duv);
    check(std::fabs(duv - 0.02) < 0.01, "duv round trip", duv, 0.02);
}

static void testHueSat() {
    const int hd = 8, sd = 4;
    std::vector<float> table(size_t(hd) * sd * 3, 0.0f);
    // A table that shifts hue by +10 degrees at every node and scales saturation by 1.1.
    for (int h = 0; h < hd; h++)
        for (int s = 0; s < sd; s++) {
            float *row = &table[(size_t(h) * sd + s) * 3];
            row[0] = 10.0f;
            row[1] = 1.1f;
            row[2] = 1.0f;
        }
    Vec3 pp = {0.35, 0.30, 0.22};
    Vec3 moved = applyHueSat2d(table.data(), hd, sd, false, pp);
    Vec3 back = inverseHueSat2d(table.data(), hd, sd, moved);
    double err = std::fabs(back[0] - pp[0]) + std::fabs(back[1] - pp[1]) + std::fabs(back[2] - pp[2]);
    check(err < 0.01, "huesat inverse", err, 0.0);
    double movedErr = std::fabs(moved[0] - pp[0]) + std::fabs(moved[1] - pp[1]) + std::fabs(moved[2] - pp[2]);
    check(movedErr > 1e-4, "huesat changes the input", movedErr, 0.0);
}

static void testLattices() {
    int ys[64], xs[64], xbs[64], wy = 0, wx = 0;
    m9Lattice(1080, 1440, ys, xs, xbs, wy, wx);
    bool inRange = wy > 0 && wx > 0;
    for (int i = 0; i < 19 && inRange; i++) inRange = ys[i] >= 0 && ys[i] < 1080;
    for (int i = 0; i < 29 && inRange; i++) inRange = xs[i] >= 0 && xs[i] < 1440 && xbs[i] >= -1 && xbs[i] < 1440;
    check(inRange, "m9 lattice in range", wy, wx);

    m10rLattice(1080, 1440, ys, xs, wy, wx);
    inRange = wy > 0 && wx > 0;
    for (int i = 0; i < 64 && inRange; i++) inRange = ys[i] >= 0 && ys[i] < 1080 && xs[i] >= 0 && xs[i] < 1440;
    check(inRange, "m10r lattice in range", wy, wx);

    m240Lattice(1080, 1440, ys, xs, wy, wx);
    inRange = wy > 0 && wx > 0;
    for (int i = 0; i < 30 && inRange; i++) inRange = ys[i] >= 0 && ys[i] < 1080 && xs[i] >= 0 && xs[i] < 1440;
    check(inRange, "m240 lattice in range", wy, wx);
}

int main() {
    std::printf("leica_wb self-test\n");
    testPlanck();
    testHueSat();
    testLattices();
    std::printf("%s (%d failure%s)\n", failures ? "FAILED" : "PASSED", failures, failures == 1 ? "" : "s");
    return failures ? 1 : 0;
}
