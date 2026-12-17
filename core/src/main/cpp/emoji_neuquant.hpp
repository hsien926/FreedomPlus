// C++17 · emoji_neuquant.hpp · Android NDK / 主机 · Java NeuQuant 位级等价移植
#pragma once

#include <array>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <vector>

/*
 * NeuQuant Neural-Net Quantization Algorithm
 * ------------------------------------------
 *
 * Copyright (c) 1994 Anthony Dekker
 *
 * NEUQUANT Neural-Net quantization algorithm by Anthony Dekker, 1994. See
 * "Kohonen neural networks for optimal colour quantization" in "Network:
 * Computation in Neural Systems" Vol. 5 (1994) pp 351-367. for a discussion of
 * the algorithm.
 *
 * Any party obtaining a copy of these files from the author, directly or
 * indirectly, is granted, free of charge, a full and unrestricted irrevocable,
 * world-wide, paid up, royalty-free, nonexclusive right and license to deal in
 * this software and documentation files (the "Software"), including without
 * limitation the rights to use, copy, modify, merge, publish, distribute,
 * sublicense, and/or sell copies of the Software, and to permit persons who
 * receive copies from any such party to do so, with the only requirement being
 * that this copyright notice remain intact.
 */
// Ported to Java 12/00 K Weiner; C++ port preserves the Java iteration order.
namespace freedom_emoji {

class NeuQuant {
public:
    // 借用输入；调用方必须使 bgr 缓冲区在 process() 结束前保持有效且不变。
    NeuQuant(const std::vector<uint8_t>& bgr, int length, int sample)
        : picture_(bgr.data()), length_(length), sample_(sample) {
        if (length < 3 || length % 3 != 0 || static_cast<std::size_t>(length) > bgr.size() ||
            sample < 1 || sample > 30) {
            throw std::invalid_argument("invalid NeuQuant BGR input");
        }
        for (int i = 0; i < netsize; ++i) {
            auto& p = network_[i];
            p[0] = p[1] = p[2] = (i << (netbiasshift + 8)) / netsize;
            frequency_[i] = intbias / netsize;
        }
    }

    std::vector<uint8_t> process() {
        learn();
        for (int i = 0; i < netsize; ++i) {
            network_[i][0] = arithmetic_shift(network_[i][0], netbiasshift);
            network_[i][1] = arithmetic_shift(network_[i][1], netbiasshift);
            network_[i][2] = arithmetic_shift(network_[i][2], netbiasshift);
            network_[i][3] = i;
        }
        build_index();
        std::array<int, netsize> index{};
        for (int i = 0; i < netsize; ++i) index[network_[i][3]] = i;
        std::vector<uint8_t> result(3 * netsize);
        int k = 0;
        for (int i = 0; i < netsize; ++i) {
            const auto& p = network_[index[i]];
            result[k++] = static_cast<uint8_t>(p[0]);
            result[k++] = static_cast<uint8_t>(p[1]);
            result[k++] = static_cast<uint8_t>(p[2]);
        }
        return result;
    }

    int map(int b, int g, int r) const {
        int best_distance = 1000;
        int best = -1;
        int i = netindex_[g];
        int j = i - 1;
        while (i < netsize || j >= 0) {
            if (i < netsize) {
                const auto& p = network_[i];
                int distance = p[1] - g;
                if (distance >= best_distance) {
                    i = netsize;
                } else {
                    ++i;
                    if (distance < 0) distance = -distance;
                    int a = p[0] - b;
                    if (a < 0) a = -a;
                    distance += a;
                    if (distance < best_distance) {
                        a = p[2] - r;
                        if (a < 0) a = -a;
                        distance += a;
                        if (distance < best_distance) {
                            best_distance = distance;
                            best = p[3];
                        }
                    }
                }
            }
            if (j >= 0) {
                const auto& p = network_[j];
                int distance = g - p[1];
                if (distance >= best_distance) {
                    j = -1;
                } else {
                    --j;
                    if (distance < 0) distance = -distance;
                    int a = p[0] - b;
                    if (a < 0) a = -a;
                    distance += a;
                    if (distance < best_distance) {
                        a = p[2] - r;
                        if (a < 0) a = -a;
                        distance += a;
                        if (distance < best_distance) {
                            best_distance = distance;
                            best = p[3];
                        }
                    }
                }
            }
        }
        return best;
    }

private:
    static_assert(sizeof(int) == 4, "NeuQuant requires Java-width int");
    static constexpr int netsize = 256;
    static constexpr int netbiasshift = 4;
    static constexpr int intbias = 1 << 16;
    static constexpr int beta = intbias >> 10;
    static constexpr int betagamma = intbias;
    static constexpr int initrad = netsize >> 3;
    static constexpr int initradius = initrad * (1 << 6);
    static constexpr int initalpha = 1 << 10;
    static constexpr int radbias = 1 << 8;
    static constexpr int alpharadbias = 1 << 18;
    const uint8_t* picture_;
    int length_;
    int sample_;
    std::array<std::array<int, 4>, netsize> network_{};
    std::array<int, netsize> netindex_{};
    std::array<int, netsize> bias_{};
    std::array<int, netsize> frequency_{};
    std::array<int, initrad> radpower_{};

    // 明确定义 Java 的有符号右移，避免依赖 C++17 对负数右移的实现选择。
    static int arithmetic_shift(int value, int bits) {
        if (value >= 0) return value >> bits;
        return -1 - static_cast<int>((static_cast<uint32_t>(-(static_cast<int64_t>(value) + 1))) >> bits);
    }

    void build_index() {
        int previous_color = 0;
        int start_position = 0;
        for (int i = 0; i < netsize; ++i) {
            auto& p = network_[i];
            int smallest_position = i;
            int smallest_value = p[1];
            for (int j = i + 1; j < netsize; ++j) {
                const auto& q = network_[j];
                if (q[1] < smallest_value) {
                    smallest_position = j;
                    smallest_value = q[1];
                }
            }
            auto& q = network_[smallest_position];
            if (i != smallest_position) {
                for (int channel = 0; channel < 4; ++channel) {
                    int value = q[channel];
                    q[channel] = p[channel];
                    p[channel] = value;
                }
            }
            if (smallest_value != previous_color) {
                netindex_[previous_color] = (start_position + i) >> 1;
                for (int j = previous_color + 1; j < smallest_value; ++j) netindex_[j] = i;
                previous_color = smallest_value;
                start_position = i;
            }
        }
        netindex_[previous_color] = (start_position + netsize - 1) >> 1;
        for (int j = previous_color + 1; j < 256; ++j) netindex_[j] = netsize - 1;
    }

    void learn() {
        if (length_ < 3 * 503) sample_ = 1;
        const int alpha_decrement = 30 + (sample_ - 1) / 3;
        int pixel = 0;
        const int sample_pixels = length_ / (3 * sample_);
        int delta = sample_pixels / 100;
        int alpha = initalpha;
        int radius = initradius;
        int rad = radius >> 6;
        if (rad <= 1) rad = 0;
        for (int i = 0; i < rad; ++i) {
            radpower_[i] = alpha * (((rad * rad - i * i) * radbias) / (rad * rad));
        }
        int step;
        if (length_ < 3 * 503) step = 3;
        else if (length_ % 499 != 0) step = 3 * 499;
        else if (length_ % 491 != 0) step = 3 * 491;
        else if (length_ % 487 != 0) step = 3 * 487;
        else step = 3 * 503;
        for (int i = 0; i < sample_pixels;) {
            int b = static_cast<int>(picture_[pixel]) << netbiasshift;
            int g = static_cast<int>(picture_[pixel + 1]) << netbiasshift;
            int r = static_cast<int>(picture_[pixel + 2]) << netbiasshift;
            int winner = contest(b, g, r);
            auto& n = network_[winner];
            n[0] -= (alpha * (n[0] - b)) / initalpha;
            n[1] -= (alpha * (n[1] - g)) / initalpha;
            n[2] -= (alpha * (n[2] - r)) / initalpha;
            if (rad != 0) alter_neighbors(rad, winner, b, g, r);
            pixel += step;
            if (pixel >= length_) pixel -= length_;
            ++i;
            if (delta == 0) delta = 1;
            if (i % delta == 0) {
                alpha -= alpha / alpha_decrement;
                radius -= radius / 30;
                rad = radius >> 6;
                if (rad <= 1) rad = 0;
                for (int j = 0; j < rad; ++j) {
                    radpower_[j] = alpha * (((rad * rad - j * j) * radbias) / (rad * rad));
                }
            }
        }
    }

    void alter_neighbors(int rad, int i, int b, int g, int r) {
        int low = i - rad;
        if (low < -1) low = -1;
        int high = i + rad;
        if (high > netsize) high = netsize;
        int j = i + 1;
        int k = i - 1;
        int m = 1;
        while (j < high || k > low) {
            int a = radpower_[m++];
            if (j < high) {
                auto& p = network_[j++];
                p[0] -= (a * (p[0] - b)) / alpharadbias;
                p[1] -= (a * (p[1] - g)) / alpharadbias;
                p[2] -= (a * (p[2] - r)) / alpharadbias;
            }
            if (k > low) {
                auto& p = network_[k--];
                p[0] -= (a * (p[0] - b)) / alpharadbias;
                p[1] -= (a * (p[1] - g)) / alpharadbias;
                p[2] -= (a * (p[2] - r)) / alpharadbias;
            }
        }
    }

    int contest(int b, int g, int r) {
        int best_distance = std::numeric_limits<int>::max();
        int best_bias_distance = best_distance;
        int best_position = -1;
        int best_bias_position = -1;
        for (int i = 0; i < netsize; ++i) {
            const auto& n = network_[i];
            int distance = n[0] - b;
            if (distance < 0) distance = -distance;
            int a = n[1] - g;
            if (a < 0) a = -a;
            distance += a;
            a = n[2] - r;
            if (a < 0) a = -a;
            distance += a;
            if (distance < best_distance) {
                best_distance = distance;
                best_position = i;
            }
            int biased_distance = distance - arithmetic_shift(bias_[i], 16 - netbiasshift);
            if (biased_distance < best_bias_distance) {
                best_bias_distance = biased_distance;
                best_bias_position = i;
            }
            int beta_frequency = arithmetic_shift(frequency_[i], 10);
            frequency_[i] -= beta_frequency;
            bias_[i] += beta_frequency << 10;
        }
        frequency_[best_position] += beta;
        bias_[best_position] -= betagamma;
        return best_bias_position;
    }
};
} // namespace freedom_emoji
