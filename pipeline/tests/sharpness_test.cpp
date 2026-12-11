// Noise-corrected sharpness, the blur rescue decision and the reference rule (M4 spec 6.4, M4 Task 4).
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <random>
#include <string>
#include <vector>

#include "edgecam/calibration.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "noise_model.h"
#include "sharpness.h"
#include "synthetic.h"

using namespace edgecam;
using namespace edgecam::testing;

namespace {

constexpr double kWhiteNoiseFactor = 0.79351806640625;   // 1 - 2 K(0, 0) + sum K^2

SyntheticSpec nightSpec() {
    SyntheticSpec s;
    s.width = 512;
    s.height = 384;
    s.cfa = Cfa::kGBRG;
    s.a = 0.5;
    s.b = 4.0;
    return s;
}

PlaneNoise calibratedNoise(const SyntheticSpec& spec, const FrameMetadata& frame, const std::string& name) {
    const std::string dir = writeSyntheticCalibration(spec, makeTempDir(name));
    CalibrationLoad load = loadCalibration(dir);
    EXPECT_EQ(load.error, CalibrationError::kNone) << load.message;
    PlaneNoise n;
    const Calibration cal = load.calibration.value_or(Calibration{});
    const Status s = noiseFor(&cal, frame, &n);
    EXPECT_TRUE(s.ok()) << s.message;
    return n;
}

std::vector<FrameSharpness> framesWith(const std::vector<double>& corrected, double noise = 1.0) {
    std::vector<FrameSharpness> out;
    for (size_t i = 0; i < corrected.size(); ++i) {
        FrameSharpness f;
        f.index = int(i);
        f.corrected = corrected[i];
        f.noise = noise;
        f.energy = corrected[i] + noise;
        out.push_back(f);
    }
    return out;
}

}  // namespace

// Every raw value 264 + N(0, sqrt(0.5 * 200 + 4)): no scene, so the band energy is the white-noise floor
// 0.79351806640625 * 104 / 4 = 20.6315 and the corrected energy is (nearly) zero.
TEST(Sharpness, NoiseFloorWhiteNoise) {
    SyntheticSpec spec = nightSpec();
    spec.frames = 4;
    SyntheticBurst burst = makeSyntheticBurst(spec);
    std::mt19937 rng(12345);
    std::normal_distribution<double> gauss(0.0, std::sqrt(0.5 * 200 + 4));
    for (uint16_t& v : burst.input.pixels) v = uint16_t(std::lround(std::clamp(264.0 + gauss(rng), 0.0, 1023.0)));
    const PlaneNoise noise = calibratedNoise(spec, burst.input.frames[0], "sharpness_white");
    const double floor = kWhiteNoiseFactor * 104.0 / 4.0;
    ASSERT_NEAR(floor, 20.6315, 1e-4);

    const int w = spec.width, h = spec.height, gw = w / 2, gh = h / 2;
    const int u0 = gw / 4, u1 = u0 + gw / 2, v0 = gh / 4, v1 = v0 + gh / 2;
    for (int f = 0; f < spec.frames; ++f) {
        MemoryBudget budget(size_t(1) << 30);
        FrameSharpness s;
        const Status st = measureSharpness(burst.input, f, noise, 1.0, budget, &s);
        ASSERT_TRUE(st.ok()) << st.message;
        EXPECT_EQ(budget.current(), 0u) << "images released after measuring";
        EXPECT_EQ(budget.peak(), size_t(2) * gw * gh * sizeof(float)) << "two float images of W/2 x H/2";
        EXPECT_EQ(s.index, f);

        // The expected floor from the plane means measured here (ruling N25: 1e-3 relative).
        const uint16_t* px = burst.input.pixels.data() + size_t(f) * w * h;
        double sumVar = 0;
        for (int p = 0; p < 4; ++p) {
            double sum = 0;
            for (int v = v0; v < v1; ++v)
                for (int u = u0; u < u1; ++u) sum += double(px[size_t(2 * v + p / 2) * w + 2 * u + p % 2]) - 64.0;
            const double sp = sum / (double(u1 - u0) * double(v1 - v0));
            sumVar += 0.5 * sp + 4.0;
        }
        const double expectedNoise = kWhiteNoiseFactor * 1.0 * sumVar / 16.0;
        EXPECT_NEAR(s.noise, expectedNoise, 1e-3 * expectedNoise) << f;
        EXPECT_NEAR(s.noise, floor, 1e-3 * floor) << f;
        EXPECT_NEAR(s.energy, floor, 0.03 * floor) << f;
        EXPECT_LE(s.corrected, 0.03 * s.noise) << f;
        EXPECT_GE(s.corrected, 0.0);
    }
}

// The correlation factor scales the noise floor.
TEST(Sharpness, CorrelationFactorScalesNoise) {
    SyntheticSpec spec = nightSpec();
    spec.frames = 1;
    SyntheticBurst burst = makeSyntheticBurst(spec);
    const PlaneNoise noise = calibratedNoise(spec, burst.input.frames[0], "sharpness_factor");
    MemoryBudget budget(size_t(1) << 30);
    FrameSharpness one, two;
    ASSERT_TRUE(measureSharpness(burst.input, 0, noise, 1.0, budget, &one).ok());
    ASSERT_TRUE(measureSharpness(burst.input, 0, noise, 2.0, budget, &two).ok());
    EXPECT_DOUBLE_EQ(two.energy, one.energy);
    EXPECT_NEAR(two.noise, 2 * one.noise, 1e-9 * one.noise);
    EXPECT_DOUBLE_EQ(two.corrected, std::max(two.energy - two.noise, 0.0));
}

TEST(Sharpness, BlurLowersEnergy) {
    SyntheticSpec spec = nightSpec();
    spec.frames = 6;
    spec.textured = true;
    SyntheticBurst burst = makeSyntheticBurst(spec);
    blurFrameHorizontally(burst, 2, 5);
    blurFrameHorizontally(burst, 5, 5);
    blurFrameHorizontally(burst, 4, 3);
    const PlaneNoise noise = calibratedNoise(spec, burst.input.frames[0], "sharpness_blur");
    std::vector<double> corrected;
    for (int f = 0; f < spec.frames; ++f) {
        MemoryBudget budget(size_t(1) << 30);
        FrameSharpness s;
        ASSERT_TRUE(measureSharpness(burst.input, f, noise, 1.0, budget, &s).ok());
        corrected.push_back(s.corrected);
    }
    for (int f : {2, 5}) EXPECT_LT(corrected[size_t(f)], corrected[4]) << f;
    for (int f : {0, 1, 3}) EXPECT_LT(corrected[4], corrected[size_t(f)]) << f;
}

TEST(Sharpness, BlurHelperAveragesSameColour) {
    SyntheticSpec spec = nightSpec();
    spec.width = 16;
    spec.height = 16;
    spec.frames = 2;
    SyntheticBurst burst = makeSyntheticBurst(spec);
    const std::vector<uint16_t> before = burst.input.pixels;
    blurFrameHorizontally(burst, 1, 3);
    const size_t frame = 16 * 16;
    // Frame 0 is untouched.
    EXPECT_TRUE(std::equal(before.begin(), before.begin() + frame, burst.input.pixels.begin()));
    auto at = [&](int x, int y) { return double(before[frame + size_t(y) * 16 + size_t(x)]); };
    auto out = [&](int x, int y) { return int(burst.input.pixels[frame + size_t(y) * 16 + size_t(x)]); };
    EXPECT_EQ(out(5, 3), int(std::lround((at(3, 3) + at(5, 3) + at(7, 3)) / 3)));
    // Clamped to the same colour at the edges: x = 0 uses 0, 0, 2; x = 15 uses 13, 15, 15.
    EXPECT_EQ(out(0, 2), int(std::lround((at(0, 2) + at(0, 2) + at(2, 2)) / 3)));
    EXPECT_EQ(out(15, 2), int(std::lround((at(13, 2) + at(15, 2) + at(15, 2)) / 3)));
}

TEST(Sharpness, Errors) {
    SyntheticSpec spec = nightSpec();
    spec.frames = 2;
    SyntheticBurst burst = makeSyntheticBurst(spec);
    PlaneNoise noise;
    MemoryBudget budget(size_t(1) << 30);
    FrameSharpness s;
    EXPECT_EQ(measureSharpness(burst.input, 2, noise, 1.0, budget, &s).code, StatusCode::kInvalidInput);
    EXPECT_EQ(measureSharpness(burst.input, -1, noise, 1.0, budget, &s).code, StatusCode::kInvalidInput);
    EXPECT_EQ(measureSharpness(burst.input, 0, noise, 1.0, budget, nullptr).code, StatusCode::kInvalidInput);
    MemoryBudget tiny(1000);
    EXPECT_EQ(measureSharpness(burst.input, 0, noise, 1.0, tiny, &s).code, StatusCode::kBudgetExceeded);
    EXPECT_EQ(tiny.current(), 0u);
    // The report index is the manifest index (ruling N21).
    burst.input.frames[1].manifestIndex = 7;
    ASSERT_TRUE(measureSharpness(burst.input, 1, noise, 1.0, budget, &s).ok());
    EXPECT_EQ(s.index, 7);
}

TEST(BlurRescue, Decision) {
    BlurRescueParams params;
    const BlurDecision d = decideBlurRescue(framesWith({10, 10, 3, 9, 7, 2}), params);
    ASSERT_TRUE(d.applied);
    EXPECT_TRUE(d.skippedReason.empty());
    ASSERT_EQ(d.frames.size(), 6u);
    const double rel[] = {1, 1, 0.3, 0.9, 0.7, 0.2};
    const double weight[] = {1, 1, 0, 1, 0.6667, 0};
    const bool rejected[] = {false, false, true, false, false, true};
    for (size_t i = 0; i < 6; ++i) {
        EXPECT_EQ(d.frames[i].index, int(i));
        EXPECT_NEAR(d.frames[i].relative, rel[i], 1e-12) << i;
        EXPECT_NEAR(d.frames[i].weight, weight[i], 1e-4) << i;
        EXPECT_EQ(d.frames[i].rejected, rejected[i]) << i;
    }
}

TEST(BlurRescue, MinFrames) {
    BlurRescueParams params;
    params.minFrames = 3;
    const BlurDecision d = decideBlurRescue(framesWith({10, 1, 2, 3}), params);
    ASSERT_TRUE(d.applied);
    ASSERT_EQ(d.frames.size(), 4u);
    EXPECT_DOUBLE_EQ(d.frames[0].weight, 1.0);
    EXPECT_DOUBLE_EQ(d.frames[3].weight, 0.2);
    EXPECT_DOUBLE_EQ(d.frames[2].weight, 0.2);
    EXPECT_DOUBLE_EQ(d.frames[1].weight, 0.0);
    EXPECT_FALSE(d.frames[0].rejected);
    EXPECT_FALSE(d.frames[2].rejected);
    EXPECT_FALSE(d.frames[3].rejected);
    EXPECT_TRUE(d.frames[1].rejected);

    // min(minFrames, N): two frames with minFrames 3 keep both.
    const BlurDecision two = decideBlurRescue(framesWith({10, 1}), params);
    EXPECT_FALSE(two.frames[1].rejected);
    EXPECT_DOUBLE_EQ(two.frames[1].weight, 0.2);
}

TEST(BlurRescue, NoDetail) {
    BlurRescueParams params;
    const BlurDecision d = decideBlurRescue(framesWith({0.1, 0.2, 0.1}), params);
    EXPECT_FALSE(d.applied);
    EXPECT_EQ(d.skippedReason, "scene detail below noise");
    ASSERT_EQ(d.frames.size(), 3u);
    for (const FrameSharpness& f : d.frames) {
        EXPECT_DOUBLE_EQ(f.weight, 1.0);
        EXPECT_FALSE(f.rejected);
    }
    // All zero (no detail at all) is skipped too, without dividing by zero.
    const BlurDecision z = decideBlurRescue(framesWith({0, 0, 0}, 0.0), params);
    EXPECT_FALSE(z.applied);
    for (const FrameSharpness& f : z.frames) EXPECT_DOUBLE_EQ(f.weight, 1.0);
}

TEST(BlurRescue, Reference) {
    BlurRescueParams params;
    BlurDecision d = decideBlurRescue(framesWith({10, 10, 3, 9, 7, 2}), params);
    EXPECT_EQ(sharpestReference(d), 0);   // tie with 1 goes to the lower index
    d.frames[0].rejected = true;
    EXPECT_EQ(sharpestReference(d), 1);

    // Skipped: the largest energy among the frames (none rejected).
    std::vector<FrameSharpness> f = framesWith({0.1, 0.2, 0.1});
    f[2].energy = 5;
    const BlurDecision s = decideBlurRescue(f, params);
    ASSERT_FALSE(s.applied);
    EXPECT_EQ(sharpestReference(s), 2);
    EXPECT_EQ(sharpestReference(BlurDecision{}), -1);
}

// Ruling N5: with blur rescue or sharpestAll and no calibration, every used base frame needs a HAL noise profile; the
// check is in the shared checks, so checkPipelineInput refuses too.
TEST(BlurRescue, UncalibratedNeedsHalProfileOnEveryUsedFrame) {
    SyntheticSpec spec = nightSpec();
    spec.width = 64;
    spec.height = 48;
    spec.frames = 6;
    SyntheticBurst burst = makeSyntheticBurst(spec);
    burst.input.frames[4].halNoiseProfile.reset();   // not a reference candidate (first 3)
    ModeParams params;
    EXPECT_TRUE(checkPipelineInput(burst.input, nullptr, params).ok());

    ModeParams rescue = params;
    rescue.blurRescue.enabled = true;
    Status s = checkPipelineInput(burst.input, nullptr, rescue);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("frame 4"), std::string::npos) << s.message;

    ModeParams sharpest = params;
    sharpest.referenceRule = ReferenceRule::kSharpestAll;
    EXPECT_EQ(checkPipelineInput(burst.input, nullptr, sharpest).code, StatusCode::kInvalidInput);

    // Frames beyond maxFrames are not used and need nothing.
    rescue.maxFrames = 4;
    EXPECT_TRUE(checkPipelineInput(burst.input, nullptr, rescue).ok());
}
