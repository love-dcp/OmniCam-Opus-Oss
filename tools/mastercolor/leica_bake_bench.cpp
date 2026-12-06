// Times one master LMT bake of the Leica looks (the cost of a white-balance change reaching the preview).
//   leica_bake_bench <dir with hncs_engine.bin, scene.bin, looks/> [threads] [repeat]
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

#include "../../app/src/main/cpp/film_prelmt.h"
#include "../../app/src/main/cpp/leica_wb.h"
#include "../../app/src/main/cpp/master_core.h"
#include "../../app/src/main/cpp/master_math.h"

// The camera hook's current look (native_hooks.h); unused by a bake.
bool masterColorLook(std::string &, float &, float &, mastercolor::Params &) { return false; }
void filmTrace(const char *, ...) {}
bool buildGrainPlan(const fotufilm::Engine &, const fotufilm::Data &, const fotufilm::Options &, const std::vector<double> &, int, double, int,
                    int, double, FilmGrainPlan &) { return false; }
bool buildHalationPlan(const fotufilm::Engine &, const std::vector<double> &, int, int, int, double, FilmHalationPlan &) { return false; }

// The frame's AWB gains of a white of this CCT through the lens' Adobe Standard profile (a phone white on the daylight / Planckian locus).
void setGains(mastercolor::Key &key) {
    leicawb::Profile src;
    if (!mastercolor::sceneLensProfile(key.lens, src)) return;
    const leicawb::Vec3 n = src.neutralOfWhite(mastercolor::detail::whiteXyz(key.cct));
    key.cameraGain = {float(1.0 / n[0]), 1.0f, float(1.0 / n[2])};
}

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    const int threads = argc > 2 ? std::atoi(argv[2]) : 1, repeat = argc > 3 ? std::atoi(argv[3]) : 3;
    std::string error;
    if (!mastercolor::loadEngine(std::string(argv[1]) + "/hncs_engine.bin", &error)) {
        std::fprintf(stderr, "engine: %s\n", error.c_str());
        return 1;
    }
    mastercolor::Key key;
    if (!mastercolor::sceneLensFor(23.0, key.lens)) return 1;
    key.ccm = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    struct Case { const char *look; float wb; };
    for (const Case c : {Case{"leica_m9", 0}, Case{"leica_m9", 1}, Case{"leica_m10r_color", 0}, Case{"leica_m240_standard", 0}}) {
        const char *look = c.look;
        key.look = look;
        key.params["wb"] = c.wb;
        for (mastercolor::Path path : {mastercolor::Path::Preview, mastercolor::Path::Main}) {
            key.path = path;
            std::vector<float> lut;
            double best = 1e30;
            for (int r = 0; r < repeat; r++) {
                key.cct = 4000 + 37 * r;   // a new white every time: no cache
                setGains(key);
                auto t0 = std::chrono::steady_clock::now();
                if (!mastercolor::bake(key, lut, threads)) { std::printf("%s: bake failed\n", look); break; }
                best = std::min(best, std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count());
            }
            std::printf("%-20s %-7s threads %d: %.1f ms\n", look, path == mastercolor::Path::Main ? "main" : "preview", threads, best);
        }
    }
    // The grey axis: the node (i, i, i) of a neutral scene, per frame CCT, white balance following the frame or locked to daylight.
    key.look = "leica_m9";
    key.path = mastercolor::Path::Main;
    constexpr int n = mastercolor::kLutSize;
    const int i = n / 2;
    const size_t node = (size_t(i) * n + i) * n + i, plane = size_t(n) * n * n;
    for (int cct : {2800, 3500, 4300, 5500, 6500, 8000}) {
        key.cct = cct;
        setGains(key);
        std::printf("grey node at %d K:", cct);
        for (float wb : {0.0f, 1.0f}) {
            key.params["wb"] = wb;
            std::vector<float> lut;
            if (!mastercolor::bake(key, lut, threads)) return 1;
            std::printf("  wb %.0f R %.4f G %.4f B %.4f (R/B %.3f)", wb, lut[node], lut[plane + node], lut[2 * plane + node], lut[node] / lut[2 * plane + node]);
        }
        std::printf("\n");
    }
    return 0;
}
