// Per-frame merge strengths (M4 spec 6.5, Task 5): c_n = temporalStrength x w_n in both the spectral and the tile-mean
// shrinkage (ruling N2); weights of 1 are M2; a small weight pulls a frame towards the reference; weights are validated
// (ruling N22).
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <optional>
#include <random>
#include <vector>

#include "align.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "merge.h"
#include "noise_model.h"
#include "synthetic.h"

using namespace edgecam;
using edgecam::testing::makeSyntheticBurst;
using edgecam::testing::SyntheticSpec;

namespace {

constexpr size_t kBudget = size_t(512) << 20;
constexpr double kBlack = 64.0;

PlaneNoise noiseModel(double a, double b) {
    PlaneNoise n;
    n.a = {a, a, a, a};
    n.b = {b, b, b, b};
    n.shape = {1, 1, 1, 1, 1, 1, 1, 1};
    return n;
}

MergeParams params(double temporal, double spatial) {
    MergeParams p;
    p.temporalStrength = temporal;
    p.spatialStrength = spatial;
    return p;
}

std::vector<AlignmentField> zeroFields(const BurstInput& in) {
    return std::vector<AlignmentField>(in.frames.size(), zeroField(in.width / 2, in.height / 2));
}

std::vector<float> merge(const BurstInput& in, int ref, const PlaneNoise& noise, const MergeParams& p,
                         const std::vector<float>& weights) {
    MemoryBudget budget(kBudget);
    std::optional<Image<float>> out = Image<float>::allocate(budget, in.width, in.height);
    EXPECT_TRUE(out.has_value());
    if (!out) return {};
    const Status s = mergeFrames(in, zeroFields(in), ref, noise, p, weights, &*out);
    EXPECT_TRUE(s.ok()) << s.message;
    return std::vector<float>(out->data(), out->data() + size_t(in.width) * in.height);
}

// Flat 200 DN above black with noise a s + b; offsets[n] added to frame n everywhere.
BurstInput flatBurst(int w, int h, int frames, const std::vector<double>& offsets, uint32_t seed) {
    SyntheticSpec spec;
    spec.width = w;
    spec.height = h;
    spec.frames = frames;
    spec.noise = false;
    BurstInput in = makeSyntheticBurst(spec).input;
    std::mt19937 rng(seed);
    std::normal_distribution<double> gauss(0.0, 1.0);
    for (int n = 0; n < frames; ++n)
        for (size_t k = 0; k < size_t(w) * size_t(h); ++k) {
            const double s = 200.0;
            const double v = kBlack + s + offsets[size_t(n)] + std::sqrt(0.5 * s + 4.0) * gauss(rng);
            in.pixels[size_t(n) * size_t(w) * size_t(h) + k] = uint16_t(std::lround(std::clamp(v, 0.0, 1023.0)));
        }
    return in;
}

double interiorMean(const std::vector<float>& img, int w, int h, int margin) {
    double sum = 0;
    size_t n = 0;
    for (int y = margin; y < h - margin; ++y)
        for (int x = margin; x < w - margin; ++x) {
            sum += img[size_t(y) * w + x];
            ++n;
        }
    return sum / double(n);
}

}  // namespace

// temporalStrength 8 with weights 0.5 is temporalStrength 4 with weights 1, bit for bit (spectral and tile mean, N2).
TEST(MergeWeights, ScalarEquivalent) {
    SyntheticSpec spec;
    spec.width = 128;
    spec.height = 96;
    spec.frames = 6;
    spec.textured = true;
    spec.seed = 7;
    const BurstInput in = makeSyntheticBurst(spec).input;
    const PlaneNoise noise = noiseModel(0.5, 4.0);
    const std::vector<float> half = merge(in, 0, noise, params(8, 1), std::vector<float>(6, 0.5f));
    const std::vector<float> ones = merge(in, 0, noise, params(4, 1), std::vector<float>(6, 1.0f));
    ASSERT_EQ(half.size(), ones.size());
    EXPECT_TRUE(half == ones);
    // And the weights matter: the same strength with weights 1 differs.
    const std::vector<float> full = merge(in, 0, noise, params(8, 1), std::vector<float>(6, 1.0f));
    EXPECT_FALSE(full == ones);
}

// Weights of 1 reproduce M2 (the M2 merge tests run with them); identical frames still give the reference back.
TEST(MergeWeights, OnesAreM2) {
    SyntheticSpec spec;
    spec.width = 64;
    spec.height = 48;
    spec.frames = 1;
    spec.seed = 3;
    const BurstInput one = makeSyntheticBurst(spec).input;
    BurstInput same = one;
    same.frames.assign(5, one.frames[0]);
    same.pixels.clear();
    for (int n = 0; n < 5; ++n) same.pixels.insert(same.pixels.end(), one.pixels.begin(), one.pixels.end());
    const PlaneNoise noise = noiseModel(0.5, 4.0);
    const std::vector<float> merged = merge(same, 2, noise, params(8, 0), std::vector<float>(5, 1.0f));
    ASSERT_EQ(merged.size(), one.pixels.size());
    for (size_t k = 0; k < merged.size(); ++k) {
        const int y = int(k) / 64, x = int(k) % 64;
        const double expect = double(one.pixels[k]) - double(one.frames[0].blackLevel[size_t(2 * (y & 1) + (x & 1))]);
        ASSERT_NEAR(merged[k], expect, 1e-3) << k;
    }
}

// Frame 3 offset by +8 DN: with weight 0.05 it is pulled towards the reference, so the merged mean moves less.
TEST(MergeWeights, SmallWeightPullsToReference) {
    const int w = 256, h = 192;
    const BurstInput in = flatBurst(w, h, 6, {0, 0, 0, 8, 0, 0}, 11);
    const PlaneNoise noise = noiseModel(0.5, 4.0);
    std::vector<float> ref(size_t(w) * h);
    for (size_t k = 0; k < ref.size(); ++k) ref[k] = float(double(in.pixels[k]) - kBlack);
    const double refMean = interiorMean(ref, w, h, 16);
    std::vector<float> wts(6, 1.0f);
    const double d1 = interiorMean(merge(in, 0, noise, params(8, 0), wts), w, h, 16) - refMean;
    wts[3] = 0.05f;
    const double d2 = interiorMean(merge(in, 0, noise, params(8, 0), wts), w, h, 16) - refMean;
    EXPECT_GT(d1, 0.0);
    EXPECT_LE(d2, 0.5 * d1) << "d1 " << d1 << " d2 " << d2;
}

// Ruling N22: one finite, non-negative weight per frame.
TEST(MergeWeights, ValidatesWeights) {
    SyntheticSpec spec;
    spec.width = 64;
    spec.height = 48;
    spec.frames = 3;
    const BurstInput in = makeSyntheticBurst(spec).input;
    const PlaneNoise noise = noiseModel(0.5, 4.0);
    MemoryBudget budget(kBudget);
    std::optional<Image<float>> out = Image<float>::allocate(budget, 64, 48);
    ASSERT_TRUE(out.has_value());
    const std::vector<AlignmentField> f = zeroFields(in);
    const float nan = std::numeric_limits<float>::quiet_NaN(), inf = std::numeric_limits<float>::infinity();
    for (const std::vector<float>& bad : {std::vector<float>{1, 1}, std::vector<float>{1, 1, 1, 1}, std::vector<float>{},
                                          std::vector<float>{1, -0.5f, 1}, std::vector<float>{1, nan, 1},
                                          std::vector<float>{1, 1, inf}}) {
        const Status s = mergeFrames(in, f, 0, noise, MergeParams{}, bad, &*out);
        EXPECT_EQ(s.code, StatusCode::kInvalidInput) << bad.size();
        EXPECT_NE(s.message.find("frameWeights"), std::string::npos) << s.message;
    }
    EXPECT_TRUE(mergeFrames(in, f, 0, noise, MergeParams{}, {1, 0, 0.3f}, &*out).ok());
}
