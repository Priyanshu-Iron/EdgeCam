// Grey image and Gaussian pyramid (spec sections 6 and 6.4): the Halide generators against a plain C++
// reference, and the pyramid driver's level sizes, constancy and budget accounting.
#include <HalideBuffer.h>
#include <gtest/gtest.h>

#include <algorithm>
#include <cstdint>
#include <random>
#include <vector>

#include "align.h"
#include "edgecam/pipeline.h"
#include "hl_bayer_to_grey.h"
#include "hl_downsample2.h"
#include "memory.h"

using namespace edgecam;

namespace {

// Reference: grey(u, v) = (b(2u, 2v) + b(2u+1, 2v) + b(2u, 2v+1) + b(2u+1, 2v+1) + 2) >> 2.
std::vector<uint16_t> referenceGrey(const std::vector<uint16_t>& b, int w, int h) {
    const int gw = w / 2, gh = h / 2;
    std::vector<uint16_t> g(size_t(gw) * gh);
    for (int v = 0; v < gh; ++v) {
        for (int u = 0; u < gw; ++u) {
            const uint32_t s = uint32_t(b[size_t(2 * v) * w + 2 * u]) + b[size_t(2 * v) * w + 2 * u + 1] +
                               b[size_t(2 * v + 1) * w + 2 * u] + b[size_t(2 * v + 1) * w + 2 * u + 1];
            g[size_t(v) * gw + u] = uint16_t((s + 2) >> 2);
        }
    }
    return g;
}

// Reference: out(u, v) = (sum_{i,j} k_i k_j in(clamp(2u + i - 2), clamp(2v + j - 2)) + 128) >> 8, k = {1, 4, 6, 4, 1}.
std::vector<uint16_t> referenceDownsample(const std::vector<uint16_t>& in, int w, int h, int* ow, int* oh) {
    static constexpr uint32_t k[5] = {1, 4, 6, 4, 1};
    *ow = (w + 1) / 2;
    *oh = (h + 1) / 2;
    std::vector<uint16_t> out(size_t(*ow) * *oh);
    for (int v = 0; v < *oh; ++v) {
        for (int u = 0; u < *ow; ++u) {
            uint32_t s = 0;
            for (int j = 0; j < 5; ++j) {
                const int y = std::clamp(2 * v + j - 2, 0, h - 1);
                for (int i = 0; i < 5; ++i) {
                    const int x = std::clamp(2 * u + i - 2, 0, w - 1);
                    s += k[i] * k[j] * in[size_t(y) * w + x];
                }
            }
            out[size_t(v) * *ow + u] = uint16_t((s + 128) >> 8);
        }
    }
    return out;
}

std::vector<uint16_t> randomImage(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> dist(0, 65535);
    std::vector<uint16_t> img(size_t(w) * h);
    for (auto& p : img) p = uint16_t(dist(rng));
    return img;
}

}  // namespace

TEST(Pyramid, GreyMatchesReference) {
    constexpr int kW = 100, kH = 70;
    std::vector<uint16_t> bayer = randomImage(kW, kH, 7);
    Halide::Runtime::Buffer<uint16_t, 2> in(bayer.data(), kW, kH);
    Halide::Runtime::Buffer<uint16_t, 2> out(kW / 2, kH / 2);
    ASSERT_EQ(hl_bayer_to_grey(in, out), 0);
    const std::vector<uint16_t> ref = referenceGrey(bayer, kW, kH);
    for (int v = 0; v < kH / 2; ++v)
        for (int u = 0; u < kW / 2; ++u) ASSERT_EQ(out(u, v), ref[size_t(v) * (kW / 2) + u]) << "at (" << u << ", " << v << ")";
}

TEST(Pyramid, DownsampleMatchesReference) {
    // Even and odd sizes; odd sizes exercise ceil(w / 2) and the clamped edge.
    const int sizes[][2] = {{100, 70}, {101, 71}, {99, 69}, {5, 3}};
    for (const auto& sz : sizes) {
        const int w = sz[0], h = sz[1];
        std::vector<uint16_t> img = randomImage(w, h, uint32_t(w * 1000 + h));
        int ow = 0, oh = 0;
        const std::vector<uint16_t> ref = referenceDownsample(img, w, h, &ow, &oh);
        Halide::Runtime::Buffer<uint16_t, 2> in(img.data(), w, h);
        Halide::Runtime::Buffer<uint16_t, 2> out(ow, oh);
        ASSERT_EQ(hl_downsample2(in, out), 0);
        for (int v = 0; v < oh; ++v)
            for (int u = 0; u < ow; ++u)
                ASSERT_EQ(out(u, v), ref[size_t(v) * ow + u]) << w << "x" << h << " at (" << u << ", " << v << ")";
    }
}

TEST(Pyramid, PyramidSizes) {
    constexpr int kW = 4096, kH = 3072;
    std::vector<uint16_t> bayer(size_t(kW) * kH, 0);
    MemoryBudget budget(size_t(1) << 30);
    Pyramid p;
    ASSERT_TRUE(buildPyramid(bayer.data(), kW, kH, budget, &p).ok());
    const int expected[4][2] = {{2048, 1536}, {1024, 768}, {256, 192}, {64, 48}};
    size_t bytes = 0;
    for (int l = 0; l < 4; ++l) {
        EXPECT_EQ(p.levels[l].width(), expected[l][0]) << "level " << l;
        EXPECT_EQ(p.levels[l].height(), expected[l][1]) << "level " << l;
        bytes += size_t(expected[l][0]) * expected[l][1] * sizeof(uint16_t);
    }
    // Only the four levels stay tracked; the intermediate /2 images were released.
    EXPECT_EQ(budget.current(), bytes);
    // Spec section 8: one pyramid is 2 (P / 4)(1 + 1/4 + 1/64 + 1/1024) bytes.
    EXPECT_EQ(bytes, size_t(2.0 * (double(kW) * kH / 4) * (1 + 1.0 / 4 + 1.0 / 64 + 1.0 / 1024)));
}

TEST(Pyramid, ConstantStaysConstant) {
    constexpr int kW = 600, kH = 402;
    std::vector<uint16_t> bayer(size_t(kW) * kH, 500);
    MemoryBudget budget(size_t(64) << 20);
    Pyramid p;
    ASSERT_TRUE(buildPyramid(bayer.data(), kW, kH, budget, &p).ok());
    for (int l = 0; l < 4; ++l) {
        const Image<uint16_t>& img = p.levels[l];
        ASSERT_GT(img.width(), 0);
        const uint16_t* d = img.data();
        for (size_t i = 0; i < size_t(img.width()) * img.height(); ++i) ASSERT_EQ(d[i], 500) << "level " << l << " index " << i;
    }
}

TEST(Pyramid, RefusesOverBudget) {
    constexpr int kW = 256, kH = 192;
    std::vector<uint16_t> bayer(size_t(kW) * kH, 0);
    MemoryBudget budget(1000);
    Pyramid p;
    const Status s = buildPyramid(bayer.data(), kW, kH, budget, &p);
    EXPECT_EQ(s.code, StatusCode::kBudgetExceeded);
    EXPECT_EQ(budget.current(), 0u);
}

TEST(Pyramid, RejectsTooSmallInput) {
    std::vector<uint16_t> bayer(4, 0);
    MemoryBudget budget(1 << 20);
    Pyramid p;
    EXPECT_EQ(buildPyramid(bayer.data(), 1, 4, budget, &p).code, StatusCode::kInvalidInput);
    EXPECT_EQ(buildPyramid(nullptr, 2, 2, budget, &p).code, StatusCode::kInvalidInput);
}
