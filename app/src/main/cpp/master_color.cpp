// Master mode: live master-colour look (HNCS, Lumix, film, Canon, Darktable, Leica M9) in place of the stock master LMT.
//
// Capture (BasicTone, gr_basictone.cpp): getLmtParams reads the frame's CCT, CCM and luxindex;
// processCore picks the path from the input size (thumbnail 1280x960 vs full); loadLut points the
// LMT directory at files/jiege/mastercolor/live/<key>, baked here on first use (master_core.cpp).
// Preview (CombineLut, MasterColor.java): the Java side writes live/<dir>/key.bin and points the
// LMT directory there; the libc path hooks bake it on the first LMTLut read.
// In a live directory LMTLut1..5 are served as LMTLut0 (the stock luma grid then interpolates
// between identical tables) unless the directory holds its own (blend mode, x8u), and every other name
// as the stock ODM lmt entry (SC / CWCM stay stock).
//
// files/jiege/mastercolor/look (written by MasterColor.java from the 大师色彩 setting) selects the look and carries the
// style's own settings (masterColorLook): "oppo" keeps the stock master LMT; any other look id is a style plugin's
// (master_style.h). A missing file means HNCS, the default. Blend mode adds the tone and colour weights (percent):
// the directory then holds all six LMTLut0..5, each the stock table blended with the look.
#include <android/log.h>
#include <camera/NdkCameraManager.h>
#include <camera/NdkCameraMetadataTags.h>
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <string_view>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

#include "master_core.h"
#include "master_camera_id.h"
#include "leica_capture.h"
#include "native_hooks.h"

void *gAlgoInterfaceHandle = nullptr;

namespace {

constexpr char kTag[] = "MasterColor";
constexpr char kRoot[] = "/data/user/0/com.oplus.camera/files/jiege/mastercolor";
constexpr char kLive[] = "/data/user/0/com.oplus.camera/files/jiege/mastercolor/live/";
constexpr char kStockLmt[] = "/odm/etc/camera/basictone/lmt/";
constexpr int kKeepDirs = 48;
constexpr int kPruneBatch = 32;
constexpr long long kKeepBytes = 192ll << 20;  // live directories are pruned past this much disk (blend tables are 19 MB each)
constexpr size_t kRecent = 8;                  // the directories most recently handed to the camera are never pruned

thread_local bool inMaster = false;  // bake I/O re-enters the libc path hooks
std::mutex bakeMutex;

bool exists(const std::string &path) {
    struct stat st{};
    return ::stat(path.c_str(), &st) == 0;
}

// Existence check that bypasses libc: the path hooks (pop_path_remap.cpp) call masterColorRemapPath from
// stat / access / open, so anything it uses must not go back through them (stat here recursed forever).
bool existsRaw(const char *path) {
    return ::syscall(__NR_faccessat, AT_FDCWD, path, F_OK) == 0;
}

bool engine() {
    if (mastercolor::engineReady()) return true;
    static std::once_flag once;
    static bool ok = false;
    std::call_once(once, [] {
        std::string error;
        ok = mastercolor::loadEngine(std::string(kRoot) + "/hncs_engine.bin", &error);
        if (ok) __android_log_print(ANDROID_LOG_INFO, kTag, "engine ready");
        else __android_log_print(ANDROID_LOG_ERROR, kTag, "engine unavailable: %s", error.c_str());
    });
    return ok;
}

void removeTree(const std::string &dir) {
    if (DIR *d = ::opendir(dir.c_str())) {
        while (dirent *e = ::readdir(d)) {
            if (!std::strcmp(e->d_name, ".") || !std::strcmp(e->d_name, "..")) continue;
            ::unlink((dir + "/" + e->d_name).c_str());
        }
        ::closedir(d);
    }
    ::rmdir(dir.c_str());
}

// Directories the camera was last pointed at (preview and capture): in use, whatever their age.
std::mutex recentMutex;
std::vector<std::string> recentDirs;

void markUsed(const std::string &dir) {
    std::lock_guard<std::mutex> lock(recentMutex);
    auto found = std::find(recentDirs.begin(), recentDirs.end(), dir);
    if (found != recentDirs.end()) recentDirs.erase(found);
    recentDirs.push_back(dir);
    if (recentDirs.size() > kRecent) recentDirs.erase(recentDirs.begin());
}

bool recentlyUsed(const std::string &dir) {
    std::lock_guard<std::mutex> lock(recentMutex);
    return std::find(recentDirs.begin(), recentDirs.end(), dir) != recentDirs.end();
}

// Keep recent tables and keys; an unbaked key may still be queued for preview loading. Oldest first once there are
// more than kKeepDirs directories or more than kKeepBytes on disk; directories in use and those younger than a
// minute stay.
void pruneNow() {
    struct Entry { long time; long long bytes; std::string path; };
    std::vector<Entry> dirs;
    const long now = ::time(nullptr);
    long long total = 0;
    if (DIR *d = ::opendir(kLive)) {
        while (dirent *e = ::readdir(d)) {
            if (e->d_name[0] == '.') continue;
            std::string path = std::string(kLive) + e->d_name;
            struct stat table{}, key{};
            bool haveTable = ::stat((path + "/LMTLut0").c_str(), &table) == 0;
            bool haveKey = ::stat((path + "/key.bin").c_str(), &key) == 0;
            if (!haveTable && !haveKey) continue;
            long long bytes = haveTable ? table.st_size : 0;
            struct stat more{};
            if (haveTable && ::stat((path + "/LMTLut1").c_str(), &more) == 0) bytes *= 6;   // blend mode: LMTLut0..5
            long time = std::max(haveTable ? long(table.st_mtime) : 0L, haveKey ? long(key.st_mtime) : 0L);
            dirs.push_back({time, bytes, path});
            total += bytes;
        }
        ::closedir(d);
    }
    if (dirs.size() <= size_t(kKeepDirs) && total <= kKeepBytes) return;
    std::sort(dirs.begin(), dirs.end(), [](const Entry &a, const Entry &b) { return a.time < b.time; });
    size_t count = dirs.size();
    int removed = 0;
    for (const Entry &entry : dirs) {
        if ((count <= size_t(kKeepDirs) && total <= kKeepBytes) || removed >= kPruneBatch) break;
        // A capture table is read a moment after it is baked; a preview table is superseded by the next one, so
        // only the directories most recently handed to the camera are kept (the preview bakes about twice a second).
        bool preview = entry.path[sizeof(kLive) - 1] == 'p';
        if ((!preview && now - entry.time <= 60) || recentlyUsed(entry.path)) continue;
        removeTree(entry.path);
        total -= entry.bytes;
        --count;
        ++removed;
    }
}

// Pruning deletes up to a few dozen files: not on a camera thread, never two at once.
void prune() {
    static std::atomic_flag running = ATOMIC_FLAG_INIT;
    if (running.test_and_set()) return;
    std::thread([] {
        inMaster = true;   // its stat calls go through the path hooks
        pruneNow();
        running.clear();
    }).detach();
}

bool writeFile(const std::string &path, const std::vector<float> &lut) {
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0660);
    bool ok = fd >= 0;
    const char *bytes = reinterpret_cast<const char *>(lut.data());
    size_t left = lut.size() * sizeof(float);
    while (ok && left > 0) {
        ssize_t n = ::write(fd, bytes, left);
        if (n <= 0) ok = false; else { bytes += n; left -= size_t(n); }
    }
    if (fd >= 0) ::close(fd);
    return ok;
}

// Writes LMTLut0 (replacement) or LMTLut0..5 (blend, or a look with slot tables) one table at a time into a
// temporary directory; commit() renames LMTLut0 last, so its presence means the directory is complete.
class TableWriter {
public:
    explicit TableWriter(const std::string &dir) : dir_(dir), tmp_(dir + ".tmp" + std::to_string(::gettid())) {
        removeTree(tmp_);
        ok_ = ::mkdir(tmp_.c_str(), 0770) == 0;
    }
    ~TableWriter() { removeTree(tmp_); }
    bool add(size_t slot, const std::vector<float> &table) {
        ok_ = ok_ && writeFile(tmp_ + "/LMTLut" + std::to_string(slot), table);
        if (ok_) count_ = std::max(count_, slot + 1);
        return ok_;
    }
    bool commit() {
        bool ok = ok_ && count_ > 0;
        if (ok) {
            if (::mkdir(dir_.c_str(), 0770) != 0 && !exists(dir_)) ok = false;
            for (size_t i = count_; ok && i-- > 0;) {
                std::string name = "/LMTLut" + std::to_string(i);
                ok = ::rename((tmp_ + name).c_str(), (dir_ + name).c_str()) == 0;
            }
        }
        return ok;
    }

private:
    std::string dir_, tmp_;
    size_t count_ = 0;
    bool ok_ = false;
};

// Bakes dir/LMTLut0 for key unless present. Caller holds no lock.
bool ensure(const std::string &dir, const mastercolor::Key &key) {
    markUsed(dir);
    if (exists(dir + "/LMTLut0")) return true;
    if (!engine()) return false;
    std::unique_lock<std::mutex> lock(bakeMutex);
    if (exists(dir + "/LMTLut0")) return true;
    ::mkdir(kRoot, 0770);
    ::mkdir(kLive, 0770);
    auto start = std::chrono::steady_clock::now();
    unsigned threads = std::max(2u, std::min(8u, std::thread::hardware_concurrency()));
    std::vector<std::vector<float>> looks;
    bool ok = mastercolor::lookTables(key, looks, int(threads));
    TableWriter writer(dir);
    size_t slots = 0;
    const size_t mid = (size_t(32) * mastercolor::kLutSize + 32) * mastercolor::kLutSize + 32;
    float centre = 0;
    auto sink = [&](int slot, const std::vector<float> &table) {
        slots = std::max(slots, size_t(slot) + 1);
        if (slot == 0) centre = table[mid];
        return writer.add(size_t(slot), table);
    };
    if (ok && key.blended()) ok = mastercolor::blendWithStock(key, looks, kStockLmt, sink, int(threads));
    else if (ok) for (size_t i = 0; ok && i < looks.size(); i++) ok = sink(int(i), looks[i]);
    ok = ok && writer.commit();
    long ms = long(std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start).count());
    if (ok) {
        __android_log_print(ANDROID_LOG_INFO, kTag, "baked %s in %ld ms (node 0.5 -> %.4f, %zu table%s, tone %.2f colour %.2f)", dir.c_str(), ms,
                            double(centre), slots, slots == 1 ? "" : "s", key.toneWeight, key.colourWeight);
    } else {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "bake FAILED for %s", dir.c_str());
    }
    lock.unlock();
    if (ok) prune();
    return ok;
}

// ---------------------------------------------------------------- frame metadata
struct RoEntry {
    size_t index;
    uint32_t tag;
    uint8_t type;
    size_t count;
    const void *data;
};
using FindEntry = int (*)(const void *, uint32_t, RoEntry *);

std::string readLibcxxString(const uint8_t *s) {
    if ((s[0] & 1) == 0) return std::string(reinterpret_cast<const char *>(s + 1), s[0] >> 1);
    size_t size;
    const char *data;
    std::memcpy(&size, s + 8, 8);
    std::memcpy(&data, s + 16, 8);
    return size < 4096 && data ? std::string(data, size) : std::string();
}

// libc++ std::map<std::string, unsigned> in-order walk: node {left, right, parent, color, pair}.
void readTagNames(const void *mapObject, std::unordered_map<std::string, uint32_t> &out) {
    if (!mapObject) return;
    const uint8_t *m = static_cast<const uint8_t *>(mapObject);
    const uint8_t *end = m + 8;
    const uint8_t *node;
    size_t size;
    std::memcpy(&node, m, 8);
    std::memcpy(&size, m + 16, 8);
    for (size_t guard = 0; node && node != end && guard < size + 1 && guard < 20000; guard++) {
        uint32_t tag;
        std::memcpy(&tag, node + 32 + 24, 4);
        out.emplace(readLibcxxString(node + 32), tag);
        const uint8_t *right;
        std::memcpy(&right, node + 8, 8);
        if (right) {
            node = right;
            for (const uint8_t *left; std::memcpy(&left, node, 8), left;) node = left;
        } else {
            for (;;) {
                const uint8_t *parent, *parentLeft;
                std::memcpy(&parent, node + 16, 8);
                std::memcpy(&parentLeft, parent, 8);
                if (parentLeft == node) { node = parent; break; }
                node = parent;
                if (node == end) break;
            }
        }
    }
}

struct FrameMeta {
    FindEntry find = nullptr;
    const void *metadata = nullptr;
    std::shared_ptr<const std::unordered_map<std::string, uint32_t>> names;

    const RoEntry *get(const char *name, RoEntry &e) const {
        if (!names) return nullptr;
        auto it = names->find(name);
        if (it == names->end() || find(metadata, it->second, &e) != 0 || e.count == 0 || !e.data) return nullptr;
        return &e;
    }
};

constexpr size_t kMaxNamesCaches = 8;
std::mutex namesMutex;
std::unordered_map<const void *, std::shared_ptr<const std::unordered_map<std::string, uint32_t>>> namesCache;
std::deque<const void *> namesCacheOrder;

bool frameMeta(void *frame, FrameMeta &m) {
    if (!gAlgoInterfaceHandle) return false;
    static FindEntry find = reinterpret_cast<FindEntry>(::dlsym(gAlgoInterfaceHandle, "find_camera_metadata_ro_entry"));
    m.find = find;
    m.metadata = *reinterpret_cast<void **>(static_cast<char *>(frame) + 0xff8);
    const void *names = *reinterpret_cast<void **>(static_cast<char *>(frame) + 0x1180);
    if (!m.find || !m.metadata || !names) return false;
    std::lock_guard<std::mutex> lock(namesMutex);
    auto found = namesCache.find(names);
    if (found == namesCache.end()) {
        auto parsed = std::make_shared<std::unordered_map<std::string, uint32_t>>();
        readTagNames(names, *parsed);
        if (parsed->empty()) return false;
        if (namesCache.size() >= kMaxNamesCaches) {
            namesCache.erase(namesCacheOrder.front());
            namesCacheOrder.pop_front();
        }
        namesCache.emplace(names, parsed);
        namesCacheOrder.push_back(names);
        found = namesCache.find(names);
    } else {
        namesCacheOrder.erase(
            std::remove(namesCacheOrder.begin(), namesCacheOrder.end(), names),
            namesCacheOrder.end());
        namesCacheOrder.push_back(names);
    }
    m.names = found->second;
    return static_cast<bool>(m.names);
}

// The scene front stage profile of a physical camera. Camera2 characteristics are read once per physical ID,
// never per zoom ratio or the logical ID; the lens is named by its 35 mm equivalent focal length.
bool cameraLens(const std::string &id, std::string &lens) {
    static std::mutex mutex;
    static std::unordered_map<std::string, std::string> cache;
    static std::unordered_map<std::string, std::chrono::steady_clock::time_point> failed;   // retried after a pause, not every frame
    static ACameraManager *manager = nullptr;
    std::lock_guard<std::mutex> lock(mutex);
    auto found = cache.find(id);
    if (found != cache.end()) { lens = found->second; return true; }
    auto now = std::chrono::steady_clock::now();
    auto miss = failed.find(id);
    if (miss != failed.end() && now - miss->second < std::chrono::seconds(2)) return false;
    if (!manager) manager = ACameraManager_create();
    if (!manager) return false;
    ACameraMetadata *metadata = nullptr;
    bool ok = ACameraManager_getCameraCharacteristics(manager, id.c_str(), &metadata) == ACAMERA_OK;
    if (ok) {
        ACameraMetadata_const_entry e;
        // A logical camera's characteristics describe only its default physical sensor; the front camera has no profile.
        ok = ACameraMetadata_getConstEntry(metadata, ACAMERA_LOGICAL_MULTI_CAMERA_PHYSICAL_IDS, &e) != ACAMERA_OK &&
             ACameraMetadata_getConstEntry(metadata, ACAMERA_LENS_FACING, &e) == ACAMERA_OK && e.count == 1 &&
             e.data.u8[0] == ACAMERA_LENS_FACING_BACK;
        double focal = 0, width = 0, height = 0;
        ok = ok && ACameraMetadata_getConstEntry(metadata, ACAMERA_LENS_INFO_AVAILABLE_FOCAL_LENGTHS, &e) == ACAMERA_OK &&
             e.count >= 1 && (focal = e.data.f[0]) > 0;
        ok = ok && ACameraMetadata_getConstEntry(metadata, ACAMERA_SENSOR_INFO_PHYSICAL_SIZE, &e) == ACAMERA_OK &&
             e.count == 2 && (width = e.data.f[0]) > 0 && (height = e.data.f[1]) > 0;
        ACameraMetadata_free(metadata);
        ok = ok && mastercolor::sceneLensFor(focal * 43.2666 / std::hypot(width, height), lens);
    }
    if (ok) cache.emplace(id, lens);
    else failed[id] = now;
    return ok;
}

}  // namespace

// look file: line 1 the look name, lines 2 and 3 the blend mode's tone and colour weights in percent (missing = 100,
// plain replacement), then one "name value" line per setting of the look's style (mastercolor::Key::params; the
// style reads, clamps and defaults them, so a setting without a line is the style's default).
bool masterColorLook(std::string &look, float &toneWeight, float &colourWeight, mastercolor::Params &params) {
    look = "hncs";
    toneWeight = colourWeight = 1;
    params.clear();
    if (FILE *file = std::fopen((std::string(kRoot) + "/look").c_str(), "re")) {
        char buf[1024] = {};
        size_t n = std::fread(buf, 1, sizeof(buf) - 1, file);
        std::fclose(file);
        buf[n] = 0;
        std::istringstream lines(buf);
        std::string line;
        for (int index = 0; std::getline(lines, line); ++index) {
            while (!line.empty() && (line.back() == ' ' || line.back() == '\r')) line.pop_back();
            if (index == 0) {
                if (!line.empty()) look = line;
            } else if (index <= 2) {
                float percent = std::strtof(line.c_str(), nullptr);
                float weight = !line.empty() && std::isfinite(percent) ? std::min(std::max(percent, 0.0f), 100.0f) / 100.0f : 1.0f;
                (index == 1 ? toneWeight : colourWeight) = weight;
            } else {
                char name[40];
                float value;
                if (std::sscanf(line.c_str(), "%39s %f", name, &value) == 2 && std::isfinite(value)) params[name] = value;
            }
        }
    }
    return look != "oppo";
}

// Reads the per-frame inputs of a master capture. False (with a logged reason) keeps it stock.
bool masterColorCaptureInfo(void *frame, int cctFromParams, MasterColorCapture &out) {
    if (!engine()) return false;
    FrameMeta m;
    if (!frameMeta(frame, m)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "capture: frame metadata unavailable, stock LMT");
        return false;
    }
    RoEntry e{};
    // A per-frame proproc gamma replaces the built-in table: its encoding is not modelled.
    if (m.get("com.oplus.bps.gamma.info", e)) {
        bool nonzero = false;
        for (size_t i = 0; i < e.count && !nonzero; i++) nonzero = static_cast<const int32_t *>(e.data)[i] != 0;
        if (nonzero) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "capture: bps.gamma.info present, stock LMT");
            return false;
        }
    }
    int cct = cctFromParams;
    if (cct < 1500 || cct > 20000) {
        if (m.get("org.quic.camera2.statsconfigs.AWBFrameControlCCT", e)) cct = static_cast<const int32_t *>(e.data)[0];
    }
    if (cct < 1500 || cct > 20000) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "capture: no CCT, stock LMT");
        return false;
    }
    bool haveCcm = false;
    if (m.get("com.oplus.ofe.ccm", e) && e.count >= 40) {
        const uint8_t *b = static_cast<const uint8_t *>(e.data);
        int32_t enable;
        std::memcpy(&enable, b, 4);
        if (enable == 1) {
            std::memcpy(out.ccm.data(), b + 4, 36);
            haveCcm = true;
        }
    }
    if (!haveCcm && m.find(m.metadata, 0x00000001 /* android.colorCorrection.transform */, &e) == 0 &&
        e.count == 9 && e.type == 5) {
        const int32_t *r = static_cast<const int32_t *>(e.data);
        for (int i = 0; i < 9; i++) out.ccm[i] = r[2 * i + 1] ? float(r[2 * i]) / float(r[2 * i + 1]) : 0.0f;
        haveCcm = true;
    }
    if (!haveCcm) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "capture: no CCM, stock LMT");
        return false;
    }
    // The frame's AWB gains (R, Gr, Gb, B) on the sensor RGB, for the styles that render the sensor's own RGB (the Leica
    // cameras). Missing or unusable: all 0, and those styles simply do not bake for this frame.
    if (m.find(m.metadata, 0x00000002 /* android.colorCorrection.gains */, &e) == 0 && e.count == 4 &&
        e.type == ACAMERA_TYPE_FLOAT && e.data) {
        const float *g = static_cast<const float *>(e.data);
        const float green = (g[1] + g[2]) / 2;
        if (green > 0 && g[0] > 0 && g[3] > 0) out.cameraGain = {g[0] / green, 1.0f, g[3] / green};
    }

    // The frame ID can be the logical camera (0); the result names the sensor used for this frame.
    int32_t frameId;
    std::memcpy(&frameId, static_cast<const char *>(frame) + 0x24, sizeof(frameId));
    const uint8_t *active = nullptr;
    size_t activeCount = 0;
    if (m.find(m.metadata, ACAMERA_LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID, &e) == 0 &&
        e.type == ACAMERA_TYPE_BYTE && e.data) {
        active = static_cast<const uint8_t *>(e.data);
        activeCount = e.count;
    }
    std::string cameraId = masterCameraId(active, activeCount, frameId);
    out.cameraId = cameraId;
    if (!cameraLens(cameraId, out.lens)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "capture: no scene profile for camera %s (frame ID %d)", cameraId.c_str(), frameId);
        return false;
    }
    float lux = -1;
    if (m.get("com.oplus.rawhdr.isp.luxindex", e)) lux = static_cast<const float *>(e.data)[0];
    else if (m.get("com.qti.chi.statsaec.AecLux", e)) lux = static_cast<const float *>(e.data)[0];
    out.cct = cct;
    out.luxIndex = int(lux);  // fcvtzs, as hybridRawGetMetadataV3
    out.luxBlend = out.luxIndex > 280;
    out.focalMm = softLightFocalMm();
    // The camera AEC's own APEX BV of the frame: the scene brightness the Leica firmware AWB takes (leica_capture.h).
    if (m.get(kAecFrameInfoTag, e)) out.bv = aecFrameBv(static_cast<const uint8_t *>(e.data), e.count);
    return true;
}

namespace {
// The scene data (CCT, lens) of the frames whose LMT was chosen, newest last, found again by the frame's post-AWB CCM: HybridRaw's ProProc,
// which runs before the filter node, has the CCM and nothing else of the frame's metadata.
struct SceneOfFrame {
    std::array<float, 9> ccm;
    int cct;
    std::string lens;
    std::chrono::steady_clock::time_point at;
};
// The preview key carries the colour matrix of the physical camera currently feeding the viewfinder. During a
// telephoto / fusion hand-over the first capture metadata can briefly report an identity matrix even though the
// preview and the soon-following ProProc pass use the lens's real matrix. Baking that early frame with identity turns
// the desk and paper silver. Keep the nearest preview matrix / point for this lens, focal stop and scene light, and use
// it only when the capture metadata is an identity transition.
struct PreviewFrame {
    std::array<float, 9> ccm;
    std::array<float, 3> gain;
    int cct;
    std::string lens;
    float focalMm;
    bool hasPoint;
    int x, y;
    std::chrono::steady_clock::time_point at;
};
// How old the newest entry may be for the film path to use it when no CCM matches. A frame's thumbnail is baked
// ahead of its ProProc pass (measured about a minute on this build), and the entry only needs the frame's colour
// temperature and lens, which hold for a scene.
constexpr int kSceneFallbackMs = 120000;
std::mutex sceneMutex;
std::vector<SceneOfFrame> sceneOfFrames;
constexpr size_t kSceneOfFrames = 12;
std::mutex previewFrameMutex;
std::vector<PreviewFrame> previewFrames;
constexpr size_t kPreviewFrames = 24;
// A still scene stops issuing new preview keys, but its physical lens and CCM remain valid. The lens, focal and CCT checks
// below reject a scene / camera switch; age only keeps a stale session from being reused indefinitely.
constexpr int kPreviewMaxAgeMs = 120000;
constexpr int kPreviewMaxCctDelta = 1200;
constexpr int kPreviewPointMaxCctDelta = 500;
constexpr float kPreviewMaxFocalDeltaMm = 3.0f;

bool nearIdentityCcm(const std::array<float, 9> &ccm) {
    for (int i = 0; i < 9; i++) {
        const float expected = (i % 4 == 0) ? 1.0f : 0.0f;
        if (!std::isfinite(ccm[i]) || std::fabs(ccm[i] - expected) > 2e-3f) return false;
    }
    return true;
}

void rememberPreviewFrame(const mastercolor::Key &key) {
    for (float value : key.ccm)
        if (!std::isfinite(value)) return;
    bool hasPoint = false;
    int x = 0, y = 0;
    const auto px = key.params.find("awb_x"), py = key.params.find("awb_y");
    if (px != key.params.end() && py != key.params.end() && std::isfinite(px->second) && std::isfinite(py->second)) {
        x = int(std::lround(px->second));
        y = int(std::lround(py->second));
        hasPoint = x >= 0 && y >= 0 && x < 4096 && y < 4096;
    }
    // An identity preview matrix is not usable, but its solved point may still be the only white for this zoom stop.
    if (nearIdentityCcm(key.ccm) && !hasPoint) return;
    const float focalMm = softLightFocalMm();
    std::lock_guard<std::mutex> lock(previewFrameMutex);
    if (previewFrames.size() >= kPreviewFrames) previewFrames.erase(previewFrames.begin());
    previewFrames.push_back(
        {key.ccm, key.cameraGain, key.cct, key.lens, focalMm, hasPoint, x, y, std::chrono::steady_clock::now()});
}

struct PreviewMatch {
    std::array<float, 9> ccm{};
    int cct = 0, x = 0, y = 0;
    float focalMm = 0;
    bool hasCcm = false, hasPoint = false;
};

// Select the preview frame of the same physical lens, around the same focal stop and scene light. This deliberately does
// not use a short age window: in a still scene the camera may not publish a new key while the user waits before the shutter.
bool previewFrameFor(const mastercolor::Key &capture, float focalMm, PreviewMatch &match) {
    std::lock_guard<std::mutex> lock(previewFrameMutex);
    const auto now = std::chrono::steady_clock::now();
    double bestScore = 1e9, bestFallbackScore = 1e9;
    PreviewMatch best, fallback;
    for (size_t i = previewFrames.size(); i-- > 0;) {
        const PreviewFrame &frame = previewFrames[i];
        if (frame.lens != capture.lens || std::abs(frame.cct - capture.cct) > kPreviewMaxCctDelta ||
            now - frame.at > std::chrono::milliseconds(kPreviewMaxAgeMs))
            continue;
        const bool hasCcm = !nearIdentityCcm(frame.ccm);
        // A valid CCM wins over an identity transition frame at an almost identical focal stop. The focal distance is
        // the primary term, so a non-identity frame from another zoom stop cannot displace the actual one.
        const double score = std::fabs(frame.focalMm - focalMm) * 20.0 + std::abs(frame.cct - capture.cct) / 100.0 +
                             (hasCcm ? 0.0 : 4.0);
        const bool focalMatch = focalMm > 0 && frame.focalMm > 0 &&
                                std::fabs(frame.focalMm - focalMm) <= kPreviewMaxFocalDeltaMm;
        if (focalMatch && score < bestScore) {
            bestScore = score;
            best.ccm = frame.ccm;
            best.cct = frame.cct;
            best.focalMm = frame.focalMm;
            best.hasCcm = hasCcm;
            best.hasPoint = frame.hasPoint && std::abs(frame.cct - capture.cct) <= kPreviewPointMaxCctDelta;
            best.x = frame.x;
            best.y = frame.y;
        }
        // The camera can stop publishing preview keys while the zoom is held still. The scene then reaches the shutter
        // before a preview frame exists at that exact 0.1x stop. A CCM belongs to the physical sensor, not the crop, so
        // the nearest valid matrix from the same lens is still safe as an identity-transition fallback. Do not reuse its
        // AWB point: that point is zoom dependent.
        if (hasCcm) {
            const double fallbackScore =
                std::fabs(frame.focalMm - focalMm) * 0.2 + std::abs(frame.cct - capture.cct) / 100.0;
            if (fallbackScore < bestFallbackScore) {
                bestFallbackScore = fallbackScore;
                fallback.ccm = frame.ccm;
                fallback.cct = frame.cct;
                fallback.focalMm = frame.focalMm;
                fallback.hasCcm = true;
                fallback.hasPoint = false;
            }
        }
    }
    if (bestScore < 1e9) {
        match = best;
        return true;
    }
    if (bestFallbackScore < 1e9) {
        match = fallback;
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "Leica preview CCM fallback: lens=%s capture %dK %.2fmm <- preview %dK %.2fmm ccm %.4f %.4f %.4f",
                            capture.lens.c_str(), capture.cct, focalMm, fallback.cct, fallback.focalMm, fallback.ccm[0],
                            fallback.ccm[1], fallback.ccm[2]);
        return true;
    }
    return false;
}

bool previewDirectory(const std::string &dir) {
    const size_t slash = dir.find_last_of('/');
    const size_t at = slash == std::string::npos ? 0 : slash + 1;
    return at < dir.size() && dir[at] == 'p';
}
}  // namespace

bool masterColorSceneOfFrame(const float ccm[9], int &cct, std::string &lens) {
    std::lock_guard<std::mutex> lock(sceneMutex);
    {
        // Rate limited: the film path asks for every ProProc tile.
        static std::chrono::steady_clock::time_point lastLog{};
        const auto nowTp = std::chrono::steady_clock::now();
        if (nowTp - lastLog > std::chrono::seconds(2)) {
            lastLog = nowTp;
            __android_log_print(ANDROID_LOG_INFO, kTag, "sceneOfFrame query %.4f %.4f %.4f, %zu stored", ccm[0], ccm[1], ccm[2],
                                sceneOfFrames.size());
            for (size_t i = 0; i < sceneOfFrames.size() && i < 4; i++)
                __android_log_print(ANDROID_LOG_INFO, kTag, "  stored[%zu] %.4f %.4f %.4f lens=%s", i, sceneOfFrames[i].ccm[0],
                                    sceneOfFrames[i].ccm[1], sceneOfFrames[i].ccm[2], sceneOfFrames[i].lens.c_str());
        }
    }
    // The newest entry, for the fallback below.
    const bool any = !sceneOfFrames.empty();
    if (any) {
        const SceneOfFrame &newest = sceneOfFrames.back();
        const auto age = std::chrono::steady_clock::now() - newest.at;
        if (age < std::chrono::milliseconds(kSceneFallbackMs)) {
            // No CCM match will follow for a frame whose BasicTone bake has not run yet (the first capture after the
            // camera started): its own thumbnail entry is the same scene, the same second.
            bool same = true;
            for (int k = 0; k < 9 && same; k++) same = std::fabs(newest.ccm[k] - ccm[k]) < 2e-3f;
            if (!same) {
                cct = newest.cct;
                lens = newest.lens;
                __android_log_print(ANDROID_LOG_INFO, kTag, "scene fallback: newest entry (%dK %s) for CCM %.4f %.4f %.4f",
                                    newest.cct, newest.lens.c_str(), ccm[0], ccm[1], ccm[2]);
                return !lens.empty();
            }
        }
    }
    for (size_t i = sceneOfFrames.size(); i-- > 0;) {
        const SceneOfFrame &frame = sceneOfFrames[i];
        bool same = true;
        for (int k = 0; k < 9 && same; k++) same = std::fabs(frame.ccm[k] - ccm[k]) < 2e-3f;
        if (same) {
            cct = frame.cct;
            lens = frame.lens;
            return true;
        }
    }
    return false;
}

// Returns the baked directory for this capture, or "" to keep the stock LMT.
// The Leica AWB plane point the preview shows now (MasterColor.java, after solving it); x < 0: none.
std::atomic<int> previewAwbX{-1}, previewAwbY{-1};

bool previewAwbPoint(int &x, int &y) {
    x = previewAwbX.load(), y = previewAwbY.load();
    return x >= 0 && y >= 0;
}

extern "C" JNIEXPORT void JNICALL Java_local_jiege_hook_mastercolor_MasterColor_nativeSetPreviewAwb(JNIEnv *, jclass, jint x, jint y) {
    previewAwbX.store(x), previewAwbY.store(y);
}

// Solves the key's look's firmware AWB from the preview sampler's windows; null when it cannot be solved.
extern "C" JNIEXPORT jintArray JNICALL Java_local_jiege_hook_mastercolor_MasterColor_nativeSolveAwbPreview(
    JNIEnv *env, jclass, jbyteArray keyBytes, jfloatArray samples, jbyteArray aecFrameInfo) {
    if (!engine() || !keyBytes || !samples) return nullptr;
    jsize kSize = env->GetArrayLength(keyBytes);
    jbyte *kData = env->GetByteArrayElements(keyBytes, nullptr);
    mastercolor::Key key;
    bool ok = kData && mastercolor::readKeyBytes(reinterpret_cast<const uint8_t *>(kData), size_t(kSize), key);
    if (kData) env->ReleaseByteArrayElements(keyBytes, kData, JNI_ABORT);
    if (!ok) return nullptr;
    const jsize count = env->GetArrayLength(samples);
    double bv = NAN;
    if (aecFrameInfo) {
        const jsize iSize = env->GetArrayLength(aecFrameInfo);
        if (jbyte *iData = env->GetByteArrayElements(aecFrameInfo, nullptr)) {
            bv = aecFrameBv(reinterpret_cast<const uint8_t *>(iData), size_t(iSize));
            env->ReleaseByteArrayElements(aecFrameInfo, iData, JNI_ABORT);
        }
    }
    jfloat *sData = env->GetFloatArrayElements(samples, nullptr);
    if (!sData) return nullptr;
    int outX = 0, outY = 0;
    const bool solved = leicaPreviewAwb(key, sData, size_t(count), bv, outX, outY);
    env->ReleaseFloatArrayElements(samples, sData, JNI_ABORT);
    if (!solved) return nullptr;
    jint out[2] = {outX, outY};
    jintArray res = env->NewIntArray(2);
    if (res) env->SetIntArrayRegion(res, 0, 2, out);
    return res;
}

std::string masterColorCaptureDir(const MasterColorCapture &capture, int width, int height) {
    if (inMaster) return {};
    inMaster = true;
    mastercolor::Key key;
    key.cct = capture.cct;
    key.ccm = capture.ccm;
    key.cameraGain = capture.cameraGain;
    key.lens = capture.lens;
    key.params = capture.params;
    key.look = capture.look;
    key.toneWeight = capture.toneWeight;
    key.colourWeight = capture.colourWeight;
    const bool firmwareAwb = leicaAwbModel(key.look, key.params) != 0;
    PreviewMatch preview;
    const bool havePreview = previewFrameFor(key, capture.focalMm, preview);
    if (firmwareAwb && nearIdentityCcm(key.ccm) && havePreview && preview.hasCcm) {
        key.ccm = preview.ccm;
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "Leica transition: identity capture CCM replaced by preview CCM %.4f %.4f %.4f lens=%s cct=%d preview=%d focal=%.2f/%.2f",
                            key.ccm[0], key.ccm[1], key.ccm[2], key.lens.c_str(), key.cct, preview.cct, capture.focalMm,
                            preview.focalMm);
    }
    // BasicTone's intermediate image is not the final photo size. At 2X / 3X the fused path reports a smaller image
    // (or processes only one plane) even though the result is a full-resolution Leica still. Classifying by area put
    // those frames on the thumbnail branch, which has no per-frame firmware point and falls back to stock LMT. Leica
    // firmware-AWB captures always use the main render; non-Leica paths keep the previous thumbnail distinction.
    key.path = firmwareAwb || long(width) * height >= 4000000 ? mastercolor::Path::Main
                                                             : mastercolor::Path::Thumbnail;
    key.luxBlend = key.path == mastercolor::Path::Main && capture.luxBlend;
    // The frame's CCM and AWB gains on the sensor RGB (the Leica styles render the sensor's own RGB) and the Leica
    // auto white balance's plane point. The main image takes them from its ProProc pass (leica_capture.cpp), which
    // made its LMT input from the very source the AWB sampled; the thumbnail is baked before the frame's ProProc
    // runs, so it takes the frame metadata's and the point the preview showed at the shutter.
    bool hasPoint = false;
    int awbX = 0, awbY = 0;
    if (key.path == mastercolor::Path::Main) {
        LeicaFrame frame;
        const bool hasPreviewPoint = havePreview && preview.hasPoint;
        if (leicaCaptureFrame(key, capture.bv, width, height, capture.luxIndex, hasPreviewPoint, preview.x, preview.y, frame)) {
            {
                static std::chrono::steady_clock::time_point lastLog{};
                const auto nowTp = std::chrono::steady_clock::now();
                if (nowTp - lastLog > std::chrono::seconds(2)) {
                    lastLog = nowTp;
                    __android_log_print(ANDROID_LOG_INFO, kTag,
                                        "ccm metadata %.4f %.4f %.4f | proproc %.4f %.4f %.4f | gain metadata %.4f %.4f proproc %.4f %.4f",
                                        capture.ccm[0], capture.ccm[1], capture.ccm[2], frame.ccm[0], frame.ccm[1], frame.ccm[2],
                                        capture.cameraGain[0], capture.cameraGain[2], frame.gain[0], frame.gain[2]);
                }
            }
            key.ccm = frame.ccm;
            key.cameraGain = frame.gain;
            hasPoint = frame.hasPoint, awbX = frame.x, awbY = frame.y;
        } else {
            __android_log_print(firmwareAwb ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN, kTag,
                                "capture: no ProProc pass for this frame, metadata CCM and gains");
        }
    } else {
        hasPoint = previewAwbPoint(awbX, awbY);
    }
    if (firmwareAwb) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "capture Leica frame %dx%d focal=%.2fmm look=%s cct=%d gain=(%.4f, %.4f) point=%d (%d,%d)",
                            width, height, capture.focalMm, key.look.c_str(), key.cct, key.cameraGain[0],
                            key.cameraGain[2], hasPoint ? 1 : 0, awbX, awbY);
    }
    // A rejected capture AWB has no safe plane point. The Leica styles already support this: without awb_x / awb_y
    // they follow the frame's own white, which is the path the preview uses and stays colour-continuous across zoom.
    if (firmwareAwb && !hasPoint)
        __android_log_print(ANDROID_LOG_INFO, kTag, "capture: %s follows the frame white (no firmware plane point)",
                            key.look.c_str());
    // The style treats a present awb_x / awb_y pair as a real firmware plane point. An earlier version wrote (0, 0)
    // even after the capture rejected its AWB, which made the renderer use the lower-left corner of the plane and turned
    // the whole frame blue. Remove both values first so "no safe point" really means "use the frame's own white".
    key.params.erase("awb_x");
    key.params.erase("awb_y");
    if (firmwareAwb && hasPoint) {
        key.params["awb_x"] = float(awbX);
        key.params["awb_y"] = float(awbY);
    }
    {
        std::lock_guard<std::mutex> lock(sceneMutex);
        if (sceneOfFrames.size() >= kSceneOfFrames) sceneOfFrames.erase(sceneOfFrames.begin());
        sceneOfFrames.push_back({key.ccm, key.cct, key.lens, std::chrono::steady_clock::now()});
    }
    std::string dir = std::string(kLive) + key.name();
    bool ok = ensure(dir, key);
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "capture camera=%s lens=%s %dx%d look=%s tone=%.2f colour=%.2f path=%s cct=%d lux=%d blend=%d ccm=[%.4f %.4f %.4f|%.4f %.4f %.4f|%.4f %.4f %.4f] -> %s",
                        capture.cameraId.c_str(), key.lens.c_str(), width, height, key.look.c_str(), key.toneWeight, key.colourWeight, key.path == mastercolor::Path::Main ? "main" : "thumbnail", key.cct, capture.luxIndex,
                        int(key.luxBlend), key.ccm[0], key.ccm[1], key.ccm[2], key.ccm[3], key.ccm[4], key.ccm[5],
                        key.ccm[6], key.ccm[7], key.ccm[8], ok ? dir.c_str() : "STOCK (bake failed)");
    inMaster = false;
    return ok ? dir : std::string();
}

// Path hook helper: bakes a preview directory on first use (its key.bin comes from Java).
//
// A bake that fails used to be retried on every open of that directory, i.e. every frame the preview
// asked for a table: each retry runs the engine and multi-threaded table generation, so a single bad
// key turned the preview into a slide show. A failure is remembered against the key file's mtime, so
// it is retried only when the key actually changes.
std::mutex bakeFailMutex;
std::map<std::string, long long> bakeFailures;

long long keyStamp(const std::string &dir) {
    struct stat info;
    return ::stat((dir + "/key.bin").c_str(), &info) == 0 ? static_cast<long long>(info.st_mtime) : -1;
}

void masterColorPreparePath(const char *path) {
    if (inMaster || !path || std::strncmp(path, kLive, sizeof(kLive) - 1) != 0) return;
    const char *rest = path + sizeof(kLive) - 1;
    const char *slash = std::strchr(rest, '/');
    if (!slash || std::strncmp(slash + 1, "LMTLut", 6) != 0) return;
    std::string dir(path, size_t(slash - path));
    inMaster = true;
    markUsed(dir);
    bool baked = exists(dir + "/LMTLut0");
    mastercolor::Key key;
    const bool haveKey = mastercolor::readKeyFile(dir + "/key.bin", key);
    // Older Java builds wrote path=Main into preview directories. The directory's p prefix is the stable discriminator.
    if (haveKey && (key.path == mastercolor::Path::Preview || previewDirectory(dir))) rememberPreviewFrame(key);
    if (!baked) {
        const long long stamp = keyStamp(dir);
        bool skip;
        {
            std::lock_guard<std::mutex> lock(bakeFailMutex);
            auto it = bakeFailures.find(dir);
            skip = it != bakeFailures.end() && it->second == stamp;
        }
        if (!skip) {
            if (haveKey && !ensure(dir, key)) {
                std::lock_guard<std::mutex> lock(bakeFailMutex);
                bakeFailures[dir] = stamp;
            }
        }
    }
    inMaster = false;
}

// Path hook helper: serves every name inside a live directory. nullptr = leave the path alone.
const char *masterColorRemapPath(const char *path, char *buf, size_t n) {
    if (!path || std::strncmp(path, kLive, sizeof(kLive) - 1) != 0) return nullptr;
    const char *rest = path + sizeof(kLive) - 1;
    const char *slash = std::strchr(rest, '/');
    if (!slash || !slash[1]) return nullptr;
    // A directory being written (dir.tmp<tid>) is not a served directory: its LMTLut1..5 are real files.
    if (std::string_view(rest, size_t(slash - rest)).find(".tmp") != std::string_view::npos) return nullptr;
    const char *name = slash + 1;
    if (!std::strcmp(name, "LMTLut0") || !std::strcmp(name, "key.bin") || std::strstr(name, ".tmp")) return nullptr;
    // The X10 BasicTone backend (bound on PKJ110 for the palette) opens the baked table as
    // LMTPhotoLut0..3 where the X9/X8 builds ask for LMTLut0..5. Without this the request fell
    // through to the stock tree, which either failed outright (null path inside readLMTLut ->
    // SIGSEGV) or served the un-graded grid (capture keeps the stock tone). Serve the baked file.
    if (!std::strncmp(name, "LMTPhotoLut", 11) && name[11] >= '0' && name[11] <= '9' && name[12] == 0) {
        char baked[512];
        std::snprintf(baked, sizeof(baked), "%.*sLMTLut%c", int(name - path), path, name[11]);
        if (existsRaw(baked)) {
            std::snprintf(buf, n, "%s", baked);
        } else {
            std::snprintf(buf, n, "%.*sLMTLut0", int(name - path), path);
        }
        return buf;
    }
    if (!std::strncmp(name, "LMTLut", 6) && name[6] >= '1' && name[6] <= '9' && name[7] == 0) {
        if (existsRaw(path)) return nullptr;  // blend mode: the six tables are all baked
        std::snprintf(buf, n, "%.*sLMTLut0", int(name - path), path);
    } else {
        std::snprintf(buf, n, "%s%s", kStockLmt, name);
    }
    return buf;
}

extern "C" JNIEXPORT jdouble JNICALL Java_local_jiege_hook_mastercolor_MasterColor_nativePreviewDistance(JNIEnv *env, jclass, jbyteArray a,
                                                                                                         jbyteArray b) {
    auto parse = [&](jbyteArray array, mastercolor::Key &key) {
        jsize size = env->GetArrayLength(array);
        jbyte *bytes = env->GetByteArrayElements(array, nullptr);
        bool ok = bytes && mastercolor::readKeyBytes(reinterpret_cast<const uint8_t *>(bytes), size_t(size), key);
        if (bytes) env->ReleaseByteArrayElements(array, bytes, JNI_ABORT);
        return ok;
    };
    mastercolor::Key ka, kb;
    if (!engine() || !parse(a, ka) || !parse(b, kb)) return 1e9;
    return mastercolor::previewDistance(ka, kb);
}

extern "C" JNIEXPORT void JNICALL Java_local_jiege_hook_mastercolor_MasterColor_nativeWarm(JNIEnv *env, jclass, jbyteArray array,
                                                                                                 jboolean background) {
    jsize size = env->GetArrayLength(array);
    jbyte *bytes = env->GetByteArrayElements(array, nullptr);
    mastercolor::Key key;
    const bool ok = bytes && mastercolor::readKeyBytes(reinterpret_cast<const uint8_t *>(bytes), size_t(size), key);
    if (bytes) env->ReleaseByteArrayElements(array, bytes, JNI_ABORT);
    if (engine() && ok) mastercolor::warmLook(key, background != JNI_FALSE);
}
