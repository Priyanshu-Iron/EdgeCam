#include <gtest/gtest.h>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <random>
#include <sstream>

#include "edgecam/io.h"
#include "edgecam/params.h"
#include "finish.h"
#include "synthetic.h"

using namespace edgecam;
using nlohmann::json;

namespace {

ModeParams preset() {
    std::ifstream file(EDGECAM_SOURCE_DIR "/params/night.json");
    std::ostringstream text;
    text << file.rdbuf();
    ModeParams p;
    const Status status = applyParamsJson(text.str(), &p);
    EXPECT_TRUE(status.ok()) << status.message;
    return p;
}

TEST(NightTone, Ev) {
    FrameMetadata ref;
    ref.fNumber = 2;
    ref.iso = 100;
    ref.exposureNs = 500000000;
    NightToneParams p;
    EXPECT_NEAR(sceneEv(ref, 0.127).value(), 3, 1e-9);
    EXPECT_NEAR(nightKey(sceneEv(ref, 0.127), p), 0.14, 1e-12);
    ref.exposureNs = 62500000;
    EXPECT_NEAR(sceneEv(ref, 0.127).value(), 6, 1e-9);
    EXPECT_NEAR(nightKey(sceneEv(ref, 0.127), p), 0.18, 1e-12);
    ref.fNumber = 1.8;
    ref.iso = 25600;
    ref.exposureNs = 50000000;
    EXPECT_NEAR(sceneEv(ref, 0.127).value(), -1.982078, 1e-6);
    EXPECT_NEAR(nightKey(sceneEv(ref, 0.127), p), 0.10, 1e-12);
    ref.fNumber.reset();
    EXPECT_FALSE(sceneEv(ref, 0.127));
    EXPECT_NEAR(nightKey({}, p), 0.14, 1e-12);
    p.key = 0.2;
    EXPECT_EQ(nightKey({}, p), 0.2);
}

TEST(NightTone, GainAndPartialBlocks) {
    MemoryBudget budget(4096);
    auto rgb = Image<float>::allocate(budget, 9, 8, 3);
    FinishParams p = preset().finish;
    p.night.key = 0.1;
    NightStats stats;
    std::fill_n(rgb->data(), 216, 0.01f);
    ASSERT_TRUE(nightGain(*rgb, {}, p, budget, &stats).ok());
    EXPECT_NEAR(stats.brightnessGain, 9.990, 1e-3);
    EXPECT_EQ(stats.keySource, "given");
    EXPECT_TRUE(stats.warnings.empty());
    for (int i = 8; i < 216; i += 9) rgb->data()[i] = 0.04f;
    ASSERT_TRUE(nightGain(*rgb, {}, p, budget, &stats).ok());
    EXPECT_NEAR(stats.logAverage, std::sqrt(0.01001 * 0.04001), 1e-7);
    std::fill_n(rgb->data(), 216, 0.0001f);
    p.night.key.reset();
    ASSERT_TRUE(nightGain(*rgb, {}, p, budget, &stats).ok());
    EXPECT_EQ(stats.brightnessGain, 64);
    EXPECT_TRUE(stats.gainCapped);
    ASSERT_EQ(stats.warnings.size(), 2u);
    EXPECT_EQ(stats.warnings[0], "no aperture: night key fixed at 0.14");
    EXPECT_NE(stats.warnings[1].find("capped at 64"), std::string::npos);
}

TEST(NightTone, BlackFloor) {
    MemoryBudget budget(4096);
    auto blocks = Image<float>::allocate(budget, 100, 10);
    std::fill_n(blocks->data(), 1000, 0.03f);
    std::fill_n(blocks->data() + 100, 10, 0.001f);
    EXPECT_NEAR(blackFloor(*blocks, 10, {}), 0.01, 1e-8);
    std::fill_n(blocks->data() + 100, 10, 0.005f);
    EXPECT_EQ(blackFloor(*blocks, 10, {}), 0.02);
}

TEST(NightTone, AdjustMatchesReference) {
    constexpr int w = 63, h = 47, plane = w * h;
    MemoryBudget budget(100000);
    auto rgb = Image<float>::allocate(budget, w, h, 3);
    std::mt19937 rng(123);
    std::uniform_real_distribution<float> dist(0, 0.05f);
    for (int i = 0; i < 3 * plane; ++i) rgb->data()[i] = dist(rng);
    Image<float> out;
    ASSERT_TRUE(nightAdjust(*rgb, 8, 0.01, {}, budget, &out).ok());
    auto v = [&](int i, int c) { return std::max(8.0 * rgb->data()[i + c * plane] - 0.01, 0.0) / 0.99; };
    auto lum = [&](int i) { return 0.2126 * v(i, 0) + 0.7152 * v(i, 1) + 0.0722 * v(i, 2); };
    // Independent 2D convolution, including corners and incomplete vector/strip tails.
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            for (int c = 0; c < 3; ++c) {
                double sum = 0, weights = 0;
                for (int j = -6; j <= 6; ++j)
                    for (int k = -6; k <= 6; ++k) {
                        const int i = std::clamp(y + j, 0, h - 1) * w + std::clamp(x + k, 0, w - 1);
                        const double weight = std::exp(-(j * j + k * k) / 8.0);
                        sum += weight * (v(i, c) - lum(i));
                        weights += weight;
                    }
                const double l = lum(y * w + x), u = std::clamp(l / 0.08, 0.0, 1.0);
                const double s = 0.6 + 0.4 * u * u * (3 - 2 * u);
                ASSERT_NEAR(out.data()[y * w + x + c * plane], std::max(l + s * sum / weights, 0.0), 1e-5);
            }
}

TEST(NightTone, GreyAndShadowDesaturation) {
    MemoryBudget budget(16384);
    auto rgb = Image<float>::allocate(budget, 16, 16, 3);
    Image<float> out;
    std::fill_n(rgb->data(), 768, 0.01f);
    ASSERT_TRUE(nightAdjust(*rgb, 8, 0.01, {}, budget, &out).ok());
    for (int i = 0; i < 768; ++i) EXPECT_NEAR(out.data()[i], 0.07 / 0.99, 1e-6);
    std::fill_n(rgb->data(), 256, 0.02f);
    NightToneParams p;
    p.chromaSigma = 0;
    ASSERT_TRUE(nightAdjust(*rgb, 1, 0, p, budget, &out).ok());
    for (int i = 0; i < 256; ++i) EXPECT_NEAR(out.data()[i], 0.0170455, 1e-6);
    MemoryBudget small(100);
    EXPECT_EQ(nightAdjust(*rgb, 1, 0, p, small, &out).code, StatusCode::kBudgetExceeded);
}

TEST(NightTone, GainAppliedOnceToSdrAndGainMap) {
    MemoryBudget budget(2000000);
    auto rgb = Image<float>::allocate(budget, 64, 48, 3);
    for (int i = 0; i < 64 * 48 * 3; ++i) rgb->data()[i] = float(i % 127) / 512.f;
    FinishParams params = preset().finish;
    params.brightness = 8;
    params.night.blackMax = 0;
    Image<float> adjusted;
    ASSERT_TRUE(nightAdjust(*rgb, 8, 0, params.night, budget, &adjusted).ok());
    ToneOutput night, manual;
    ASSERT_TRUE(toneAndOutput(std::move(*rgb), {}, params, {}, budget, &night).ok());
    params.night.enabled = false;
    params.brightness = 1;
    ASSERT_TRUE(toneAndOutput(std::move(adjusted), {}, params, {}, budget, &manual).ok());
    EXPECT_EQ(night.gainUsed, 8);
    EXPECT_EQ(night.finished.rgb, manual.finished.rgb);
    ASSERT_TRUE(night.gainMap && manual.gainMap);
    EXPECT_EQ(night.gainMap->values, manual.gainMap->values);
}

TEST(NightTone, Params) {
    ModeParams p = preset();
    for (const char* invalid : {R"({"brightnessRule":"bad"})", R"({"night":{"blackMax":1}})",
                                R"({"night":{"evBright":0}})", R"({"night":{"chromaSigma":-1}})",
                                R"({"night":{"key":0}})", R"({"night":{"shadowKnee":0}})"})
        EXPECT_FALSE(applyParamsJson(std::string("{\"finish\":") + invalid + "}", &p).ok());
    EXPECT_TRUE(applyParamsJson(R"({"finish":{"night":{"key":0.17}}})", &p).ok());
    EXPECT_EQ(p.finish.night.key.value(), 0.17);
    EXPECT_TRUE(applyParamsJson(R"({"finish":{"night":{"key":null}}})", &p).ok());
    EXPECT_FALSE(p.finish.night.key);
}

TEST(NightTone, EndToEnd) {
    auto burst = edgecam::testing::makeSyntheticBurst({});
    for (auto& frame : burst.input.frames) frame.fNumber = 1.8;
    ModeParams p = preset();
    p.maxFrames = 8;
    auto out = runPipeline(std::move(burst.input), nullptr, p);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    ASSERT_TRUE(out.finished && out.gainMap);
    EXPECT_EQ(out.finished->width, 240);
    EXPECT_EQ(out.finished->height, 176);
    const auto r = json::parse(out.reportJson);
    EXPECT_EQ(r["night"]["enabled"], true);
    EXPECT_EQ(r["night"]["keySource"], "ev");
    EXPECT_EQ(r["night"]["brightnessGain"], r["brightnessGain"]);
    EXPECT_GT(r["timingsMs"]["nightAdjust"], 0);
    EXPECT_LE(r["trackedPeakBytes"], r["estimatedPeakBytes"]);
    out = runPipeline(edgecam::testing::makeSyntheticBurst({}).input, nullptr, {});
    ASSERT_TRUE(out.status.ok());
    EXPECT_EQ(json::parse(out.reportJson)["night"], json({{"enabled", false}}));
}

TEST(Memory, StageBNight) {
    const auto p = preset();
    EXPECT_EQ(estimatePeakStages(4096, 3072, 15, 0, p).b, 734439184u);
    EXPECT_EQ(estimatePeakBytes(4096, 3072, 15, 0, p), 734439184u);
}

void checkBurst(const char* name, int frames) {
    namespace fs = std::filesystem;
    const char* root = std::getenv("EDGECAM_DATA");
    if (!root || !*root) GTEST_SKIP();
    const auto folder = fs::path(root) / "bursts" / name;
    auto store = fs::path(root) / "calibration/store/0";
    if (!fs::exists(store / "calibration.json")) store = fs::path(root) / "calibration/provisional/0";
    if (!fs::exists(folder) || !fs::exists(store / "calibration.json")) GTEST_SKIP();
    auto cal = loadCalibration(store.string());
    ASSERT_TRUE(cal.calibration) << cal.message;
    BurstInput in;
    const auto status = loadBurstFolder(folder.string(), frames, &in);
    ASSERT_TRUE(status.ok()) << status.message;
    ModeParams p = preset();
    p.maxFrames = frames;
    auto out = runPipeline(std::move(in), &*cal.calibration, p);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    ASSERT_TRUE(out.finished);
    EXPECT_EQ(out.finished->width, 4080);
    EXPECT_EQ(out.finished->height, 3056);
    const auto r = json::parse(out.reportJson);
    EXPECT_LT(r["night"]["ev"].get<double>(), 3);
    EXPECT_GE(r["night"]["key"], 0.10);
    EXPECT_LE(r["night"]["key"], 0.14);
    EXPECT_GE(r["blurRescue"]["framesMerged"], 3);
    EXPECT_LE(r["trackedPeakBytes"], r["estimatedPeakBytes"]);
    EXPECT_LE(r["estimatedPeakBytes"], 805306368);
}

TEST(RealDataNight, NightBurst) { checkBurst("2026-12-11_21-59-36", 15); }
TEST(RealDataNight, ShortBurst) { checkBurst("2026-12-11_21-17-27", 10); }

}  // namespace
