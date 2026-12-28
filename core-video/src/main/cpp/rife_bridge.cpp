#include <jni.h>
#include <algorithm>
#include <cmath>
#include <memory>
#include <string>
#include "net.h"
#include "rife/rife_ops.h"

DEFINE_LAYER_CREATOR(Warp)

namespace {
// GL textures contain linear SDR. RIFE expects display-referred RGB in [0,1].
struct Transfer {
    float encode[256];
    unsigned char decode[4097];
    Transfer() {
        for (int i = 0; i < 256; ++i) encode[i] = std::pow(i / 255.f, 1.f / 2.2f);
        for (int i = 0; i <= 4096; ++i) decode[i] = std::lround(std::pow(i / 4096.f, 2.2f) * 255.f);
    }
};

bool run(ncnn::Net& net, const unsigned char* a, const unsigned char* b, unsigned char* out,
         int width, int height, float t) {
    static const Transfer transfer;
    // Bound activation memory with overlapping tiles, retaining the interior of each.
    constexpr int tile = 384, halo = 64;
    for (int y = 0; y < height; y += tile) {
        for (int x = 0; x < width; x += tile) {
            const int w = std::min(tile, width - x), h = std::min(tile, height - y);
            const int pw = ((w + 31) / 32) * 32 + 2 * halo;
            const int ph = ((h + 31) / 32) * 32 + 2 * halo;
            ncnn::Mat left(pw, ph, 3), right(pw, ph, 3), step(pw, ph, 1);
            if (left.empty() || right.empty() || step.empty()) return false;
            step.fill(t);
            for (int c = 0; c < 3; ++c) {
                float* l = left.channel(c);
                float* r = right.channel(c);
                for (int j = 0; j < ph; ++j) {
                    const int row = std::clamp(y + j - halo, 0, height - 1) * width;
                    for (int i = 0; i < pw; ++i) {
                        const int p = 4 * (row + std::clamp(x + i - halo, 0, width - 1)) + c;
                        *l++ = transfer.encode[a[p]];
                        *r++ = transfer.encode[b[p]];
                    }
                }
            }
            auto ex = net.create_extractor();
            ncnn::Mat image;
            if (ex.input("in0", left) || ex.input("in1", right) || ex.input("in2", step) ||
                ex.extract("out0", image) || image.w != pw || image.h != ph || image.c != 3 ||
                image.elempack != 1 || image.elemsize != sizeof(float)) return false;
            for (int c = 0; c < 3; ++c) {
                const float* plane = image.channel(c);
                for (int j = 0; j < h; ++j) {
                    const float* row = plane + (j + halo) * pw + halo;
                    unsigned char* dst = out + 4 * ((y + j) * width + x);
                    for (int i = 0; i < w; ++i) {
                        if (!std::isfinite(row[i])) return false;
                        dst[4*i+c] = transfer.decode[std::lround(std::clamp(row[i], 0.f, 1.f) * 4096)];
                        dst[4*i+3] = 255;
                    }
                }
            }
        }
    }
    return true;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_agclio_core_video_RifeNative_open(JNIEnv* env, jobject, jstring directory) {
    const char* raw = env->GetStringUTFChars(directory, nullptr);
    if (!raw) return 0;
    std::string dir(raw);
    env->ReleaseStringUTFChars(directory, raw);
    static const bool gpu = ncnn::create_gpu_instance() == 0 && ncnn::get_gpu_count() > 0;
    auto net = std::make_unique<ncnn::Net>();
    net->opt.num_threads = 2;
    net->opt.use_vulkan_compute = gpu;
    net->opt.use_fp16_storage = gpu;
    net->opt.use_fp16_packed = gpu;
    net->opt.use_fp16_arithmetic = false;
    if (gpu) net->set_vulkan_device(ncnn::get_default_gpu_index());
    if (net->register_custom_layer("rife.Warp", Warp_layer_creator) ||
        net->load_param((dir + "/flownet.param").c_str()) ||
        net->load_model((dir + "/flownet.bin").c_str())) return 0;
    return reinterpret_cast<jlong>(net.release());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_agclio_core_video_RifeNative_interpolate(JNIEnv* env, jobject, jlong handle,
        jobject a, jobject b, jobject out, jint width, jint height, jfloat t) {
    if (!handle || width <= 0 || height <= 0 || !(t > 0 && t < 1)) return false;
    const jlong bytes = 4LL * width * height;
    for (jobject buf : {a, b, out}) if (env->GetDirectBufferCapacity(buf) < bytes) return false;
    auto data = [env](jobject buf) { return static_cast<unsigned char*>(env->GetDirectBufferAddress(buf)); };
    return run(*reinterpret_cast<ncnn::Net*>(handle), data(a), data(b), data(out), width, height, t);
}

extern "C" JNIEXPORT void JNICALL
Java_com_agclio_core_video_RifeNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<ncnn::Net*>(handle);
}
