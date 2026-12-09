#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>

#include "lsfg_3_1.hpp"
#include "lsfg_3_1p.hpp"

#include <array>
#include <cstdint>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

namespace {

void* const androidLibrary = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
using AllocateBuffer = int (*)(const AHardwareBuffer_Desc*, AHardwareBuffer**);
using ReleaseBuffer = void (*)(AHardwareBuffer*);
const auto allocateBuffer = androidLibrary ? reinterpret_cast<AllocateBuffer>(
    dlsym(androidLibrary, "AHardwareBuffer_allocate")) : nullptr;
const auto releaseBuffer = androidLibrary ? reinterpret_cast<ReleaseBuffer>(
    dlsym(androidLibrary, "AHardwareBuffer_release")) : nullptr;

using Codes = std::unordered_map<uint32_t, std::vector<uint8_t>>;

uint32_t shaderId(const std::string& name) {
    static const std::unordered_map<std::string, uint32_t> standard{
        {"mipmaps", 255}, {"generate", 256},
        {"alpha[0]", 267}, {"alpha[1]", 268}, {"alpha[2]", 269}, {"alpha[3]", 270},
        {"beta[0]", 275}, {"beta[1]", 276}, {"beta[2]", 277}, {"beta[3]", 278}, {"beta[4]", 279},
        {"gamma[0]", 257}, {"gamma[1]", 259}, {"gamma[2]", 260}, {"gamma[3]", 261}, {"gamma[4]", 262},
        {"delta[0]", 257}, {"delta[1]", 263}, {"delta[2]", 264}, {"delta[3]", 265}, {"delta[4]", 266},
        {"delta[5]", 258}, {"delta[6]", 271}, {"delta[7]", 272}, {"delta[8]", 273}, {"delta[9]", 274},
    };
    static const std::unordered_map<std::string, uint32_t> performance{
        {"p_mipmaps", 255}, {"p_generate", 256},
        {"p_alpha[0]", 290}, {"p_alpha[1]", 291}, {"p_alpha[2]", 292}, {"p_alpha[3]", 293},
        {"p_beta[0]", 298}, {"p_beta[1]", 299}, {"p_beta[2]", 300}, {"p_beta[3]", 301}, {"p_beta[4]", 302},
        {"p_gamma[0]", 280}, {"p_gamma[1]", 282}, {"p_gamma[2]", 283}, {"p_gamma[3]", 284}, {"p_gamma[4]", 285},
        {"p_delta[0]", 280}, {"p_delta[1]", 286}, {"p_delta[2]", 287}, {"p_delta[3]", 288}, {"p_delta[4]", 289},
        {"p_delta[5]", 281}, {"p_delta[6]", 294}, {"p_delta[7]", 295}, {"p_delta[8]", 296}, {"p_delta[9]", 297},
    };
    const auto& table = name.starts_with("p_") ? performance : standard;
    const auto row = table.find(name);
    if (row == table.end()) throw std::runtime_error("Unknown LSFG shader " + name);
    return row->second;
}

Codes readCodes(JNIEnv* env, jbyteArray packed) {
    std::vector<uint8_t> bytes(env->GetArrayLength(packed));
    env->GetByteArrayRegion(packed, 0, bytes.size(), reinterpret_cast<jbyte*>(bytes.data()));
    auto readWord = [&](size_t index) {
        return uint32_t(bytes[index]) << 24 | uint32_t(bytes[index + 1]) << 16 |
                uint32_t(bytes[index + 2]) << 8 | uint32_t(bytes[index + 3]);
    };
    Codes codes;
    for (size_t offset = 0; offset < bytes.size();) {
        if (bytes.size() - offset < 8) throw std::runtime_error("Invalid LSFG resource header");
        const uint32_t id = readWord(offset);
        const uint32_t length = readWord(offset + 4);
        offset += 8;
        if (length < 20 || length % 4 || length > bytes.size() - offset ||
                readWord(offset) != 0x03022307u || id < 304 || id > 400) {
            throw std::runtime_error("Invalid LSFG shader resource");
        }
        codes.emplace(id, std::vector<uint8_t>(bytes.begin() + offset, bytes.begin() + offset + length));
        offset += length;
    }
    if (codes.size() != 96) throw std::runtime_error("Incomplete LSFG resource cache");
    return codes;
}

struct GlImage {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLImageKHR image = EGL_NO_IMAGE_KHR;
    AHardwareBuffer* buffer = nullptr;
    GLuint texture = 0;
    GLuint fbo = 0;

    GlImage() = default;
    GlImage(const GlImage&) = delete;
    GlImage& operator=(const GlImage&) = delete;

    void allocate(uint32_t width, uint32_t height, uint32_t format, bool input) {
        const auto nativeBuffer = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
            eglGetProcAddress("eglGetNativeClientBufferANDROID"));
        const auto create = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
            eglGetProcAddress("eglCreateImageKHR"));
        using Bind = void (*)(GLenum, GLvoid*);
        const auto bind = reinterpret_cast<Bind>(eglGetProcAddress("glEGLImageTargetTexture2DOES"));
        display = eglGetCurrentDisplay();
        if (!nativeBuffer || !create || !bind || !allocateBuffer || !releaseBuffer || display == EGL_NO_DISPLAY)
            throw std::runtime_error("EGL Android HardwareBuffer interop unavailable");

        const AHardwareBuffer_Desc desc{
            .width = width,
            .height = height,
            .layers = 1,
            .format = format,
            .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT,
        };
        if (allocateBuffer(&desc, &buffer) != 0)
            throw std::runtime_error("AHardwareBuffer allocation failed");
        const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        image = create(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, nativeBuffer(buffer), attrs);
        if (image == EGL_NO_IMAGE_KHR) throw std::runtime_error("EGLImage import failed");
        glGenTextures(1, &texture);
        glBindTexture(GL_TEXTURE_2D, texture);
        bind(GL_TEXTURE_2D, image);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        if (input) {
            glGenFramebuffers(1, &fbo);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw std::runtime_error("LSFG input framebuffer is incomplete");
        }
        if (glGetError() != GL_NO_ERROR) throw std::runtime_error("GL HardwareBuffer import failed");
    }

    ~GlImage() {
        if (fbo) glDeleteFramebuffers(1, &fbo);
        if (texture) glDeleteTextures(1, &texture);
        if (image != EGL_NO_IMAGE_KHR) {
            const auto destroy = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
                eglGetProcAddress("eglDestroyImageKHR"));
            if (destroy) destroy(display, image);
        }
        if (buffer) releaseBuffer(buffer);
    }
};

struct Session {
    const VkExtent2D extent;
    const bool performance;
    std::array<GlImage, 2> inputs;
    std::vector<GlImage> outputs;
    int32_t id = -1;
    uint64_t submitted = 0;
    bool initialized = false;

    Session(int width, int height, int count, bool perf)
        : extent{static_cast<uint32_t>(width), static_cast<uint32_t>(height)},
          performance(perf), outputs(count) {}

    void initialize(bool hdr, bool fp16, float flow, Codes codes) {
        const uint32_t format = hdr ? AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM
                                    : AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        const auto vkFormat = hdr ? VK_FORMAT_A2B10G10R10_UNORM_PACK32 : VK_FORMAT_R8G8B8A8_UNORM;
        for (auto& input : inputs) input.allocate(extent.width, extent.height, format, true);
        std::vector<AHardwareBuffer*> outputBuffers;
        for (auto& output : outputs) {
            output.allocate(extent.width, extent.height, format, false);
            outputBuffers.push_back(output.buffer);
        }

        const auto load = [codes = std::make_shared<const Codes>(std::move(codes)), fp16](
                const std::string& name) { return codes->at(shaderId(name) + (fp16 ? 49 : 98)); };
        // The pinned Android framegen selects the first Vulkan GPU for this ID.
        constexpr uint64_t selectDefaultGpu = 0x1463ABAC;
        initialized = true;
        if (performance) {
            LSFG_3_1P::initialize(selectDefaultGpu, hdr, 1.0f / flow, outputs.size(), load);
            id = LSFG_3_1P::createContextFromAHB(inputs[0].buffer, inputs[1].buffer, outputBuffers, extent, vkFormat);
        } else {
            LSFG_3_1::initialize(selectDefaultGpu, hdr, 1.0f / flow, outputs.size(), load);
            id = LSFG_3_1::createContextFromAHB(inputs[0].buffer, inputs[1].buffer, outputBuffers, extent, vkFormat);
        }
    }

    void copy(GLuint source, GlImage& destination) const {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, source);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination.fbo);
        glDisable(GL_SCISSOR_TEST);
        glBlitFramebuffer(0, 0, extent.width, extent.height, 0, 0, extent.width, extent.height,
                          GL_COLOR_BUFFER_BIT, GL_NEAREST);
        if (glGetError() != GL_NO_ERROR) throw std::runtime_error("LSFG input copy failed");
    }

    void dispatch() {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glFinish();
        if (performance) {
            LSFG_3_1P::presentContext(id, -1, {});
            LSFG_3_1P::waitIdle();
        } else {
            LSFG_3_1::presentContext(id, -1, {});
            LSFG_3_1::waitIdle();
        }
        submitted++;
    }

    void generate(GLuint before, GLuint after, bool contiguous) {
        if (!contiguous || submitted == 0) {
            copy(before, inputs[0]);
            copy(before, inputs[1]);
            dispatch();
        }
        copy(after, inputs[submitted % 2]);
        dispatch();
    }

    ~Session() {
        if (!initialized) return;
        glFinish();
        if (performance) LSFG_3_1P::finalize();
        else LSFG_3_1::finalize();
    }
};

// The upstream engines use process-global Vulkan device state. A single active
// playback session owns that state, including across surface recreation.
std::mutex sessionMutex;
Session* active = nullptr;

void report(JNIEnv* env, const std::exception& error) {
    __android_log_print(ANDROID_LOG_ERROR, "BiliAnime4K-LSFG", "%s", error.what());
    const auto type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, error.what());
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_bilivideo_plus_lsfg_LsfgNative_create(JNIEnv* env, jobject,
        jint width, jint height, jint count, jboolean hdr, jboolean performance,
        jboolean fp16, jfloat flow, jbyteArray codes) {
    std::lock_guard guard(sessionMutex);
    try {
        if (active) throw std::runtime_error("Another playback surface is already using LSFG");
        if (count < 1 || count > 7 || flow < 0.25f || flow > 1.0f ||
            width * flow < 64 || height * flow < 64)
            throw std::runtime_error("LSFG needs at least 64 pixels per side at the selected flow scale");
        auto session = std::make_unique<Session>(width, height, count, performance);
        session->initialize(hdr, fp16, flow, readCodes(env, codes));
        active = session.release();
        return reinterpret_cast<jlong>(active);
    } catch (const std::exception& error) {
        report(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_bilivideo_plus_lsfg_LsfgNative_generate(JNIEnv* env, jobject, jlong handle,
        jint before, jint after, jboolean contiguous) {
    std::lock_guard guard(sessionMutex);
    try {
        const auto session = reinterpret_cast<Session*>(handle);
        if (!session || session != active) throw std::runtime_error("LSFG session is closed");
        session->generate(before, after, contiguous);
    } catch (const std::exception& error) {
        report(env, error);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bilivideo_plus_lsfg_LsfgNative_texture(JNIEnv* env, jobject, jlong handle, jint index) {
    std::lock_guard guard(sessionMutex);
    try {
        const auto session = reinterpret_cast<Session*>(handle);
        if (!session || session != active) throw std::runtime_error("LSFG session is closed");
        return session->outputs.at(index).texture;
    } catch (const std::exception& error) {
        report(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_bilivideo_plus_lsfg_LsfgNative_destroy(JNIEnv*, jobject, jlong handle) {
    std::lock_guard guard(sessionMutex);
    const auto session = reinterpret_cast<Session*>(handle);
    if (session && session == active) {
        delete session;
        active = nullptr;
    }
}
