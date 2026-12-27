// JNI bridge for Real-ESRGAN x4plus via ncnn (Vulkan or CPU).
//
// Kotlin does the tiling and bitmap conversion; this file only runs one tile:
//   ncnnLoadNet(param, bin, useVulkan) -> handle
//   ncnnReleaseNet(handle)
//   ncnnUpscaleTile(handle, rgbBytes, w, h) -> rgbBytes (4w x 4h)
//
// ncnn is compiled with -fno-exceptions / -fno-rtti; keep this file plain C++.
#include <jni.h>

#include <net.h>

#include <android/log.h>
#include <cstdint>
#include <cstring>

namespace {

ncnn::Net* to_net(jlong handle) {
    return reinterpret_cast<ncnn::Net*>(handle);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_eu_dracievajko_lenswright_RealEsrganNcnnEngine_ncnnLoadNet(
        JNIEnv* env, jobject /*thiz*/, jstring param_path, jstring bin_path,
        jboolean use_vulkan) {
    if (param_path == nullptr || bin_path == nullptr) {
        return 0;
    }
    const char* param = env->GetStringUTFChars(param_path, nullptr);
    const char* bin = env->GetStringUTFChars(bin_path, nullptr);
    if (param == nullptr || bin == nullptr) {
        if (param) env->ReleaseStringUTFChars(param_path, param);
        if (bin) env->ReleaseStringUTFChars(bin_path, bin);
        return 0;
    }
    auto* net = new ncnn::Net();
    net->opt.use_vulkan_compute = use_vulkan == JNI_TRUE;
    net->opt.num_threads = 2;
    net->opt.use_fp16_packed = true;
    net->opt.use_fp16_storage = true;
    net->opt.use_fp16_arithmetic = true;
    // Cooperative matrices give a wrong picture on Mali-G925 (vivo V2415).
    net->opt.use_cooperative_matrix = false;
    if (net->opt.use_vulkan_compute) {
        net->set_vulkan_device(0);
    }
    const int rc_param = net->load_param(param);
    const int rc_model = net->load_model(bin);
    if (rc_param != 0 || rc_model != 0) {
        // Log before releasing the JNI UTF pointers; they are invalid after
        // ReleaseStringUTFChars and must never be read again.
        __android_log_print(ANDROID_LOG_ERROR, "realesrgan_jni",
                            "ncnnLoadNet failed: rc_param=%d rc_model=%d param=%s bin=%s",
                            rc_param, rc_model, param, bin);
        env->ReleaseStringUTFChars(param_path, param);
        env->ReleaseStringUTFChars(bin_path, bin);
        delete net;
        return 0;
    }
    env->ReleaseStringUTFChars(param_path, param);
    env->ReleaseStringUTFChars(bin_path, bin);
    return reinterpret_cast<jlong>(net);
}

extern "C" JNIEXPORT void JNICALL
Java_eu_dracievajko_lenswright_RealEsrganNcnnEngine_ncnnReleaseNet(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    delete to_net(handle);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_eu_dracievajko_lenswright_RealEsrganNcnnEngine_ncnnUpscaleTile(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jbyteArray rgb, jint w, jint h) {
    ncnn::Net* net = to_net(handle);
    if (net == nullptr || w <= 0 || h <= 0) {
        return nullptr;
    }
    const jsize len = env->GetArrayLength(rgb);
    if (len != static_cast<jsize>(w) * h * 3) {
        return nullptr;
    }
    jbyte* src = env->GetByteArrayElements(rgb, nullptr);
    if (src == nullptr) {
        return nullptr;
    }
    ncnn::Mat in = ncnn::Mat::from_pixels(
            reinterpret_cast<const unsigned char*>(src),
            ncnn::Mat::PIXEL_RGB, w, h);
    env->ReleaseByteArrayElements(rgb, src, JNI_ABORT);
    const float norm[3] = {1.f / 255.f, 1.f / 255.f, 1.f / 255.f};
    in.substract_mean_normalize(nullptr, norm);

    ncnn::Extractor ex = net->create_extractor();
    int rc_in = ex.input("data", in);
    ncnn::Mat out;
    int rc_out = ex.extract("output", out);
    if (rc_in != 0 || rc_out != 0) {
        __android_log_print(ANDROID_LOG_WARN, "realesrgan_jni",
                            "tile %dx%d: input rc=%d extract rc=%d", in.w, in.h,
                            rc_in, rc_out);
    }
    if (rc_in != 0 || rc_out != 0 || out.empty()) {
        return nullptr;
    }
    const int ow = out.w;
    const int oh = out.h;
    if (ow <= 0 || oh <= 0) {
        return nullptr;
    }

    // Some GPU drivers run the graph and return a wrong picture. Shrunk back, the
    // result has to look like the input; otherwise the caller retries on the CPU.
    const int scale = ow / w;
    if (scale < 1 || out.c < 3 || out.elempack != 1 || oh != h * scale) {
        return nullptr;
    }
    double diff = 0.0;
    for (int c = 0; c < 3; ++c) {
        for (int y = 0; y < h; ++y) {
            const float* pin = in.channel(c).row(y);
            for (int x = 0; x < w; ++x) {
                float sum = 0.f;
                for (int dy = 0; dy < scale; ++dy) {
                    const float* pout = out.channel(c).row(y * scale + dy);
                    for (int dx = 0; dx < scale; ++dx) sum += pout[x * scale + dx];
                }
                const float d = pin[x] - sum / (scale * scale);
                diff += d < 0.f ? -d : d;
            }
        }
    }
    diff /= 3.0 * w * h;
    __android_log_print(ANDROID_LOG_INFO, "realesrgan_jni", "tile %dx%d vulkan=%d difference %.4f",
                        w, h, net->opt.use_vulkan_compute, diff);
    if (!(diff < 0.12)) {
        return nullptr;
    }

    // The network works in 0..1, pixels are 0..255. to_pixels clamps the rest.
    const float denorm[3] = {255.f, 255.f, 255.f};
    out.substract_mean_normalize(nullptr, denorm);

    // Use ncnn's to_pixels to safely convert output to interleaved RGB bytes.
    // This handles elempack conversion internally and avoids null-pointer
    // crashes that occurred with manual channel() access on some devices.
    jbyteArray result = env->NewByteArray(static_cast<jsize>(ow) * oh * 3);
    if (result == nullptr) {
        return nullptr;
    }
    jbyte* dst = env->GetByteArrayElements(result, nullptr);
    if (dst == nullptr) {
        return nullptr;
    }
    out.to_pixels(reinterpret_cast<unsigned char*>(dst), ncnn::Mat::PIXEL_RGB);
    env->ReleaseByteArrayElements(result, dst, 0);
    return result;
}
