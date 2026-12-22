#include <gtest/gtest.h>
#include <nlohmann/json.hpp>
#include <random>

#include "colour.h"
#include "edgecam/params.h"
#include "night_wb.h"
#include "synthetic.h"

using namespace edgecam;
using nlohmann::json;

namespace {
class NightWbTest : public ::testing::Test {
protected:
    MemoryBudget budget{1024 * 1024};
    Image<float> image = std::move(*Image<float>::allocate(budget, 256, 192));
    WhiteBalanceParams params;

    void SetUp() override {
        params.mode = "night";
        std::mt19937 rng(42);
        std::uniform_real_distribution<float> grey(0.05f, 0.5f);
        for (int y = 0; y < 192; y += 16)
            for (int x = 0; x < 256; x += 16) {
                const float rho = grey(rng);
                fillBlock(x, y, 0.5f * rho, rho, 0.8f * rho);
            }
    }

    void fillBlock(int x, int y, float r, float g, float b) {
        const float pattern[] = {g, b, r, g};
        for (int i = y; i < y + 16; ++i)
            for (int j = x; j < x + 16; ++j)
                image.data()[i * 256 + j] = 959 * pattern[2 * (i % 2) + j % 2];
    }

    NightWb measure() { return nightWhiteBalance(image, Cfa::kGBRG, 1023, 64, {0.6f, 1, 0.7f}, params); }
};

TEST_F(NightWbTest, RecoversIlluminant) {
    const auto wb = measure();
    EXPECT_EQ(wb.blockFraction, 1);
    EXPECT_NEAR(wb.sogNeutral[0], 0.5, 1e-5);
    EXPECT_EQ(wb.sogNeutral[1], 1);
    EXPECT_NEAR(wb.sogNeutral[2], 0.8, 1e-5);
}

TEST_F(NightWbTest, BlendAndRetain) {
    params.retainCast = 0;
    auto wb = measure();
    EXPECT_NEAR(wb.finalNeutral[0], 0.547723, 1e-5);
    EXPECT_NEAR(wb.finalNeutral[2], 0.748331, 1e-5);
    EXPECT_NEAR(wb.gains[0], 1.825742, 1e-5);
    EXPECT_NEAR(wb.gains[2], 1.336306, 1e-5);
    EXPECT_NEAR(wb.angleDeg, 5.896386, 1e-3);
    params.retainCast = 0.1;
    wb = measure();
    EXPECT_NEAR(wb.gains[0], 1.719077, 1e-5);
    EXPECT_NEAR(wb.gains[2], 1.298122, 1e-5);
}

TEST_F(NightWbTest, TooFewBlocks) {
    std::fill_n(image.data(), 256 * 192, 1.0f);
    const auto wb = measure();
    EXPECT_EQ(wb.source, "hal");
    EXPECT_EQ(wb.blendUsed, 0);
    ASSERT_EQ(wb.warnings.size(), 1u);
    EXPECT_EQ(wb.warnings.front(), "night white balance: too few usable blocks, HAL white balance used");
    EXPECT_NEAR(wb.gains[0], 1.583667, 1e-5);
    EXPECT_NEAR(wb.gains[2], 1.378516, 1e-5);
}

TEST_F(NightWbTest, ClippedExcluded) {
    for (int y = 0; y < 192; y += 16)
        for (int x = 0; x < 128; x += 16) fillBlock(x, y, 0.95f, 0.2f, 0.2f);
    const auto wb = measure();
    EXPECT_EQ(wb.blockFraction, 0.5);
    EXPECT_NEAR(wb.sogNeutral[0], 0.5, 1e-5);
    EXPECT_NEAR(wb.sogNeutral[2], 0.8, 1e-5);
    params.minBlockFraction = 0.51;
    EXPECT_EQ(measure().source, "hal");
}

TEST(NightWb, ApplyGains) {
    ColourSetup s;
    applyWhiteBalanceGains({2, 1, 1.25}, Cfa::kGBRG, &s);
    EXPECT_EQ(s.wbPerPosition, (std::array<float, 4>{1, 1.25f, 2, 1}));
}

TEST(NightWb, HalModeUnchanged) {
    auto run = [](const std::string& text) {
        ModeParams p;
        const auto status = applyParamsJson(text, &p);
        EXPECT_TRUE(status.ok()) << status.message;
        return runPipeline(edgecam::testing::makeSyntheticBurst({}).input, nullptr, p);
    };
    const auto baseline = run("{}");
    const auto hal = run(R"({"finish":{"whiteBalance":{"mode":"hal"}}})");
    const auto night = run(R"({"finish":{"whiteBalance":{"mode":"night","blend":0,"retainCast":0}}})");
    ASSERT_TRUE(baseline.finished && hal.finished && night.finished) << night.status.message;
    EXPECT_EQ(baseline.finished->rgb, hal.finished->rgb);
    EXPECT_EQ(json::parse(hal.reportJson)["whiteBalance"]["source"], "hal");
    EXPECT_EQ(json::parse(night.reportJson)["whiteBalance"]["source"], "blend");
    ASSERT_EQ(baseline.finished->rgb.size(), night.finished->rgb.size());
    for (size_t i = 0; i < night.finished->rgb.size(); ++i)
        ASSERT_LE(std::abs(baseline.finished->rgb[i] - night.finished->rgb[i]), 1);
}

TEST(Params, WhiteBalanceMode) {
    ModeParams p;
    const auto status = applyParamsJson(R"({"finish":{"whiteBalance":{"mode":"grey"}}})", &p);
    EXPECT_EQ(status.code, StatusCode::kInvalidInput);
    EXPECT_EQ(status.message, "whiteBalance.mode must be hal or night");
    EXPECT_FALSE(applyParamsJson(R"({"finish":{"whiteBalance":{"blend":2}}})", &p).ok());
    EXPECT_FALSE(applyParamsJson(R"({"finish":{"whiteBalance":{"minkowskiP":0}}})", &p).ok());
    EXPECT_FALSE(applyParamsJson(R"({"finish":{"whiteBalance":{"minSignal":0.95}}})", &p).ok());
}
}  // namespace
