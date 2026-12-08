// GPU preview sampler for the Leica styles' own auto white balance, inside the BasicTone preview program itself.
//
// The BasicTone shader carries an injected Leica branch (LeicaAwbSampler.inject): with uLeicaSample set, each fragment of a small
// target outputs one of the camera's windows, sampled from the shader's own source sampler: model 1 the M9's 19 x 29 lattice in a
// 58 x 19 viewport (R/G windows in columns 0..28, B windows one column left in 29..57), model 2 the M240's 30 x 30 grid. Right after the stock BasicTone draw, the same draw is issued once more with that
// target bound and the uniform set: the program, its source texture and its geometry are whatever the stock draw used, so nothing
// here needs to know where the source texture lives. The target is read back asynchronously through a 2-slot PBO.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <jni.h>

#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

#include "master_math.h"

namespace {

constexpr char kTag[] = "LeicaPreviewGl";
constexpr int kM9Rows = 19, kM9Cols = 29, kM9Windows = kM9Rows * kM9Cols;
constexpr int kM240Side = 30;
constexpr int kM10rSide = 64;
constexpr int kFboW = kM10rSide;     // large enough for M9 (58x19), M240 (30x30) and M10-R (64x64)
constexpr int kFboH = kM10rSide;

// model 9 is the calibration grid: a uniform 29 x 19 read of the source texture (LeicaAwbSampler.inject).
constexpr int kCalibModel = 9;

int viewportW(int model) { return model == 1 ? kM9Cols * 2 : model == 2 ? kM240Side : model == kCalibModel ? kM9Cols : kM10rSide; }
int viewportH(int model) { return model == 1 ? kM9Rows : model == 2 ? kM240Side : model == kCalibModel ? kM9Rows : kM10rSide; }

struct Target {
    bool initTried = false, ok = false;
    GLuint fbo = 0, tex = 0;
    GLuint pbo[2] = {0, 0};
    GLenum readType = GL_UNSIGNED_BYTE;
    size_t byteSize = size_t(kFboW) * kFboH * 4;
    int writeSlot = 0, pendingSlot = 0, pendingModel = 0, passModel = 0;
    bool pending = false;
};

std::mutex targetsMutex;
std::unordered_map<uintptr_t, std::unique_ptr<Target>> targets;
// Insertion order, so the oldest context's entry can be dropped when the map grows: its target would be rebuilt
// from scratch anyway, and a dead context's entry would otherwise sit here for the life of the process.
std::deque<uintptr_t> targetOrder;
constexpr size_t kMaxTargets = 8;

Target *currentTarget() {
    EGLContext ctx = eglGetCurrentContext();
    if (ctx == EGL_NO_CONTEXT) return nullptr;
    std::lock_guard<std::mutex> lock(targetsMutex);
    const uintptr_t key = reinterpret_cast<uintptr_t>(ctx);
    auto &t = targets[key];
    if (!t) {
        t = std::make_unique<Target>();
        targetOrder.push_back(key);
        while (targetOrder.size() > kMaxTargets) {
            targets.erase(targetOrder.front());
            targetOrder.pop_front();
        }
    }
    return t.get();
}

// Creates the target; leaves the caller's texture and framebuffer bindings as they were.
void init(Target &t) {
    t.initTried = true;
    GLint prevTex = 0, prevFbo = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prevTex);
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prevFbo);
    glGenFramebuffers(1, &t.fbo);
    glGenTextures(1, &t.tex);
    glBindFramebuffer(GL_FRAMEBUFFER, t.fbo);
    glBindTexture(GL_TEXTURE_2D, t.tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    // Half float when glReadPixels can return it, else RGBA8.
    bool ok = false;
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, kFboW, kFboH, 0, GL_RGBA, GL_HALF_FLOAT, nullptr);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t.tex, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
        GLint fmt = 0, type = 0;
        glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_FORMAT, &fmt);
        glGetIntegerv(GL_IMPLEMENTATION_COLOR_READ_TYPE, &type);
        if (fmt == GL_RGBA && (type == GL_HALF_FLOAT || type == GL_FLOAT)) {
            t.readType = GLenum(type);
            ok = true;
        }
    }
    if (!ok) {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, kFboW, kFboH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t.tex, 0);
        ok = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
        t.readType = GL_UNSIGNED_BYTE;
    }
    const size_t texel = t.readType == GL_FLOAT ? 16 : t.readType == GL_HALF_FLOAT ? 8 : 4;
    t.byteSize = size_t(kFboW) * kFboH * texel;
    glBindTexture(GL_TEXTURE_2D, GLuint(prevTex));
    glBindFramebuffer(GL_FRAMEBUFFER, GLuint(prevFbo));
    if (!ok) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "sample target incomplete");
        return;
    }
    GLint prevPbo = 0;
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &prevPbo);
    glGenBuffers(2, t.pbo);
    for (GLuint b : t.pbo) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, b);
        glBufferData(GL_PIXEL_PACK_BUFFER, GLsizeiptr(t.byteSize), nullptr, GL_STREAM_READ);
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, GLuint(prevPbo));
    t.ok = true;
    __android_log_print(ANDROID_LOG_INFO, kTag, "sample target %dx%d readType=0x%x", kFboW, kFboH, unsigned(t.readType));
}

// State the extra draw changes, restored after it.
struct PassState {
    GLint drawFbo = 0, readFbo = 0, pbo = 0;
    GLint viewport[4] = {0, 0, 0, 0};
    GLboolean blend = GL_FALSE, scissor = GL_FALSE, depth = GL_FALSE, stencil = GL_FALSE;
    bool saved = false;
};
thread_local PassState pass;

void setEnabled(GLenum cap, GLboolean on) {
    if (on) glEnable(cap); else glDisable(cap);
}

}  // namespace

// Before the extra draw: binds the sample target and sets uLeicaSample to the model. False when no target can be used.
extern "C" JNIEXPORT jboolean JNICALL Java_local_jiege_hook_mastercolor_LeicaAwbSampler_nativeBeginPass(JNIEnv *, jclass, jint loc, jint model) {
    Target *t = currentTarget();
    if (!t || loc < 0 || model < 1 || (model > 3 && model != kCalibModel) || t->pending) return JNI_FALSE;
    if (!t->initTried) init(*t);
    if (!t->ok) return JNI_FALSE;
    PassState &s = pass;
    glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &s.drawFbo);
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &s.readFbo);
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &s.pbo);
    glGetIntegerv(GL_VIEWPORT, s.viewport);
    s.blend = glIsEnabled(GL_BLEND);
    s.scissor = glIsEnabled(GL_SCISSOR_TEST);
    s.depth = glIsEnabled(GL_DEPTH_TEST);
    s.stencil = glIsEnabled(GL_STENCIL_TEST);
    s.saved = true;
    glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
    glViewport(0, 0, viewportW(model), viewportH(model));
    t->passModel = model;
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glUniform1i(loc, model);
    return JNI_TRUE;
}

// After the extra draw: clears uLeicaSample, queues the readback, restores the stock state.
extern "C" JNIEXPORT void JNICALL Java_local_jiege_hook_mastercolor_LeicaAwbSampler_nativeEndPass(JNIEnv *, jclass, jint loc) {
    Target *t = currentTarget();
    PassState &s = pass;
    if (!t || !s.saved) return;
    s.saved = false;
    glUniform1i(loc, 0);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, t->pbo[t->writeSlot]);
    glReadPixels(0, 0, viewportW(t->passModel), viewportH(t->passModel), GL_RGBA, t->readType, nullptr);
    const GLenum err = glGetError();
    if (err == GL_NO_ERROR) {
        t->pendingSlot = t->writeSlot;
        t->writeSlot ^= 1;
        t->pendingModel = t->passModel;
        t->pending = true;
    } else {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "sample readback error 0x%x", unsigned(err));
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, GLuint(s.pbo));
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, GLuint(s.drawFbo));
    glBindFramebuffer(GL_READ_FRAMEBUFFER, GLuint(s.readFbo));
    glViewport(s.viewport[0], s.viewport[1], s.viewport[2], s.viewport[3]);
    setEnabled(GL_BLEND, s.blend);
    setEnabled(GL_SCISSOR_TEST, s.scissor);
    setEnabled(GL_DEPTH_TEST, s.depth);
    setEnabled(GL_STENCIL_TEST, s.stencil);
}

// The queued readback as RGB triples of LMT-input codes: M9 551 R/G windows then 551 B windows, M240 900 windows row major; null when
// none is queued or it was taken for another model.
extern "C" JNIEXPORT jfloatArray JNICALL Java_local_jiege_hook_mastercolor_LeicaAwbSampler_nativeDrain(JNIEnv *env, jclass, jint model) {
    Target *t = currentTarget();
    if (!t || !t->pending) return nullptr;
    t->pending = false;
    if (t->pendingModel != model) return nullptr;
    const int width = viewportW(model);
    GLint prevPbo = 0;
    glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &prevPbo);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, t->pbo[t->pendingSlot]);
    const void *mapped = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, GLsizeiptr(t->byteSize), GL_MAP_READ_BIT);
    std::vector<float> out;
    if (mapped) {
        auto readPx = [&](size_t px, float *dst) {
            for (int ch = 0; ch < 3; ch++) {
                if (t->readType == GL_HALF_FLOAT) dst[ch] = mastercolor::detail::halfToFloat(static_cast<const uint16_t *>(mapped)[px * 4 + ch]);
                else if (t->readType == GL_FLOAT) dst[ch] = static_cast<const float *>(mapped)[px * 4 + ch];
                else dst[ch] = static_cast<const uint8_t *>(mapped)[px * 4 + ch] / 255.0f;
            }
        };
        if (model == kCalibModel) {
            out.resize(size_t(kM9Windows) * 3);
            for (int w = 0; w < kM9Windows; w++) readPx(size_t(w), out.data() + size_t(w) * 3);
        } else if (model == 1) {
            out.resize(size_t(kM9Windows) * 2 * 3);
            for (int i = 0; i < kM9Rows; i++)
                for (int j = 0; j < kM9Cols; j++) {
                    const int w = i * kM9Cols + j;
                    readPx(size_t(i) * width + size_t(j), out.data() + size_t(w) * 3);
                    readPx(size_t(i) * width + size_t(kM9Cols + j), out.data() + size_t(kM9Windows + w) * 3);
                }
        } else {
            const int side = model == 2 ? kM240Side : kM10rSide;
            out.resize(size_t(side) * side * 3);
            for (int w = 0; w < side * side; w++) readPx(size_t(w), out.data() + size_t(w) * 3);
        }
        glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, GLuint(prevPbo));
    if (out.empty()) return nullptr;
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    if (arr) env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}
