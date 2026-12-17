// C++17 · emoji_palette.cpp · Android JNI / host JVM · 等价 GIF 调色板与像素索引
// 调色板逻辑来自本项目 EmojiGifEncoder；Glide 3.8.0 的原作者声明和授权见
// assets/licenses/glide-3.8.0-gif-encoder.txt；NeuQuant 许可同时保留在对应头文件。
#include <jni.h>
#include <algorithm>
#include <cstdint>
#include <exception>
#include <new>
#include <unordered_map>
#include <vector>
#include "emoji_neuquant.hpp"

namespace {
constexpr int bayer_4[] = {0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5};

bool clear(jint pixel, bool transparency) {
    return transparency && (static_cast<uint32_t>(pixel) >> 24) < 128;
}

int distance(const std::vector<uint8_t>& map, int index, int b, int g, int r) {
    const int db = b - map[index * 3];
    const int dg = g - map[index * 3 + 1];
    const int dr = r - map[index * 3 + 2];
    return db * db + dg * dg + dr * dr;
}

int nearest_other(const std::vector<uint8_t>& map) {
    int closest = 1;
    int best = 0x7fffffff;
    for (int i = 1; i < 256; ++i) {
        const int diff = distance(map, i, map[0], map[1], map[2]);
        if (diff < best) { best = diff; closest = i; }
    }
    return closest;
}

std::vector<uint8_t> create_palette(const std::vector<jint>& argb, int width, int height, bool transparency) {
    const int start = transparency ? 1 : 0;
    std::vector<uint8_t> result(768 + argb.size(), 0);
    std::unordered_map<uint32_t, int> exact;
    exact.reserve(256);
    bool quantize = false;
    for (size_t i = 0; i < argb.size(); ++i) {
        if (clear(argb[i], transparency)) continue;
        const auto color = static_cast<uint32_t>(argb[i]) & 0xffffff;
        auto found = exact.find(color);
        int entry;
        if (found == exact.end()) {
            if (start + static_cast<int>(exact.size()) == 256) { quantize = true; break; }
            entry = start + static_cast<int>(exact.size());
            exact.emplace(color, entry);
            result[entry * 3] = static_cast<uint8_t>(color >> 16);
            result[entry * 3 + 1] = static_cast<uint8_t>(color >> 8);
            result[entry * 3 + 2] = static_cast<uint8_t>(color);
        } else entry = found->second;
        result[768 + i] = static_cast<uint8_t>(entry);
    }
    if (!quantize) return result;

    std::vector<uint8_t> bgr(argb.size() * 3);
    int length = 0;
    for (const jint pixel : argb) {
        if (clear(pixel, transparency)) continue;
        const auto value = static_cast<uint32_t>(pixel);
        bgr[length++] = static_cast<uint8_t>(value);
        bgr[length++] = static_cast<uint8_t>(value >> 8);
        bgr[length++] = static_cast<uint8_t>(value >> 16);
    }
    freedom_emoji::NeuQuant quantizer(bgr, length, 6);
    const auto learned = quantizer.process();
    const int non_transparent = transparency ? nearest_other(learned) : 0;
    for (size_t i = 0; i < learned.size(); i += 3) {
        result[i] = learned[i + 2];
        result[i + 1] = learned[i + 1];
        result[i + 2] = learned[i];
    }
    if (transparency) result[0] = result[1] = result[2] = 0;
    for (int y = 0, i = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x, ++i) {
            const jint pixel = argb[i];
            if (clear(pixel, transparency)) { result[768 + i] = 0; continue; }
            const auto value = static_cast<uint32_t>(pixel);
            const int b = value & 255, g = (value >> 8) & 255, r = (value >> 16) & 255;
            int mapped = quantizer.map(b, g, r);
            if (distance(learned, mapped, b, g, r) > 36) {
                const int dither = bayer_4[(y & 3) * 4 + (x & 3)] / 2 - 3;
                mapped = quantizer.map(std::clamp(b + dither, 0, 255), std::clamp(g + dither, 0, 255), std::clamp(r + dither, 0, 255));
            }
            if (transparency && mapped == 0) mapped = non_transparent;
            result[768 + i] = static_cast<uint8_t>(mapped);
        }
    }
    return result;
}

void throw_java(JNIEnv* env, const char* type, const char* message) noexcept {
    // 原有 pending 异常优先，尤其不可把 JVM 的 OOM 清掉再继续分配。
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_fplus_core_hook_logic_gif_NativeEmojiPalette_native_1palette(
    JNIEnv* env, jclass, jintArray argb, jint width, jint height, jboolean transparency) {
    if (env->ExceptionCheck()) return nullptr;
    if (argb == nullptr || width < 1 || height < 1 || width > 65535 || height > 65535 ||
        static_cast<int64_t>(width) * height > 1'048'576) {
        throw_java(env, "java/lang/IllegalArgumentException", "Invalid palette dimensions");
        return nullptr;
    }
    const jsize count = env->GetArrayLength(argb);
    if (env->ExceptionCheck()) return nullptr;
    if (static_cast<int64_t>(width) * height != count) {
        throw_java(env, "java/lang/IllegalArgumentException", "Invalid palette pixel count");
        return nullptr;
    }
    try {
        std::vector<jint> pixels(static_cast<size_t>(count));
        env->GetIntArrayRegion(argb, 0, count, pixels.data());
        if (env->ExceptionCheck()) return nullptr;
        const auto result = create_palette(pixels, width, height, transparency != JNI_FALSE);
        jbyteArray output = env->NewByteArray(static_cast<jsize>(result.size()));
        if (output == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetByteArrayRegion(output, 0, static_cast<jsize>(result.size()), reinterpret_cast<const jbyte*>(result.data()));
        if (env->ExceptionCheck()) return nullptr;
        return output;
    } catch (const std::bad_alloc&) {
        throw_java(env, "java/lang/OutOfMemoryError", "Native palette allocation failed");
    } catch (const std::exception&) {
        throw_java(env, "java/io/IOException", "Native palette computation failed");
    } catch (...) {
        throw_java(env, "java/io/IOException", "Unexpected native palette failure");
    }
    return nullptr;
}
