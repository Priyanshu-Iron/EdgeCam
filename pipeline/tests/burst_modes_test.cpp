#include <gtest/gtest.h>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <cmath>
#include <fstream>
#include <sstream>

#include "burst_modes.h"
#include "edgecam/params.h"
#include "synthetic.h"

using namespace edgecam;
using nlohmann::json;

namespace {

ModeParams preset(const std::string& name) {
    std::ifstream file(std::string(EDGECAM_SOURCE_DIR) + "/params/" + name + ".json");
    std::ostringstream text;
    text << file.rdbuf();
    ModeParams params;
    const auto status = applyParamsJson(text.str(), &params);
    EXPECT_TRUE(status.ok()) << status.message;
    return params;
}

TEST(BurstModes, RefinesFractionalMotion) {
    MemoryBudget budget(100000);
    auto ref = Image<uint16_t>::allocate(budget, 64, 64);
    auto alt = Image<uint16_t>::allocate(budget, 64, 64);
    auto sample = [](double x, double y) {
        return uint16_t(std::lround(400 + 80 * std::sin(x * 0.42) + 100 * std::cos(y * 0.51)));
    };
    for (int y = 0; y < 64; ++y) for (int x = 0; x < 64; ++x) {
        ref->data()[64*y+x] = sample(x, y);
        alt->data()[64*y+x] = sample(x - 1.375, y + 0.25);
    }
    auto shift = refineShift(*ref, *alt, 32, 32, 1, 0, 1);
    EXPECT_NEAR(shift.x, 2.75, 0.08);
    EXPECT_NEAR(shift.y, -0.5, 0.08);
    EXPECT_GT(shift.quality, 0.9);
}

TEST(BurstModes, SuperResPreservesUniformColourAndEdges) {
    for (Cfa cfa : {Cfa::kRGGB, Cfa::kGRBG, Cfa::kGBRG, Cfa::kBGGR}) {
        edgecam::testing::SyntheticSpec spec;
        spec.width = 134; spec.height = 98; spec.frames = 4;
        spec.cfa = cfa; spec.flat = true; spec.noise = false;
        auto burst = edgecam::testing::makeSyntheticBurst(spec);
        auto out = runPipeline(std::move(burst.input), nullptr, preset("superres"));
        ASSERT_TRUE(out.status.ok()) << out.status.message;
        ASSERT_TRUE(out.finished && out.gainMap);
        EXPECT_FALSE(out.linear);
        EXPECT_EQ(out.finished->width, 118);
        EXPECT_EQ(out.finished->height, 82);
        const auto& pixels = out.finished->rgb;
        EXPECT_GT(*std::min_element(pixels.begin(), pixels.end()), 30);
        EXPECT_LE(*std::max_element(pixels.begin(), pixels.end()) - *std::min_element(pixels.begin(), pixels.end()), 3);
        const auto report = json::parse(out.reportJson);
        EXPECT_EQ(report["superRes"]["diverseTileFraction"], 0);
        EXPECT_LE(report["trackedPeakBytes"], report["estimatedPeakBytes"]);
    }
}

TEST(BurstModes, ShiftedSamplesImproveOverSingleFrameOnGrating) {
    constexpr int w = 192, h = 128;
    BurstInput b;
    b.width = w; b.height = h;
    const std::vector<Shift> shifts{{0,0}, {1,0}, {0,1}, {1,1}, {0.5f,0}, {1.5f,0}, {0.5f,1}, {1.5f,1}};
    std::vector<std::vector<Shift>> flow;
    auto wave = [](double x) { return 0.45 + 0.3 * std::cos(2 * std::acos(-1.0) * 0.34 * x); };
    for (auto shift : shifts) {
        flow.emplace_back((w/16+1)*(h/16+1), shift);
        b.frames.emplace_back();
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x)
            b.pixels.push_back(uint16_t(std::round(1000 * wave(x - shift.x))));
    }
    ColourSetup colour;
    colour.wbPerPosition.fill(1);
    colour.ccm = {1,0,0, 0,1,0, 0,0,1};
    MemoryBudget budget(1000000);
    auto rgb = Image<float>::allocate(budget, w, h, 3);
    BurstStats stats;
    auto error = [&]() {
        const auto status = superResolve(b, flow, std::vector<float>(flow.size(), 1), colour, nullptr, 1, 1000, *rgb, stats);
        EXPECT_TRUE(status.ok());
        double sum = 0;
        for (int x = 0; x < w; ++x) sum += std::pow(rgb->data()[w*64+x] - wave(w/4 + 0.5*x - 0.25), 2);
        return sum;
    };
    const auto multi = error();
    EXPECT_EQ(stats.diverseFraction, 1);
    flow.resize(1);
    EXPECT_LT(multi, 0.6 * error());
}

TEST(BurstModes, RegistersMovingStarsAndRejectsTransient) {
    constexpr int w = 256, h = 192, n = 7;
    BurstInput b;
    b.width = w; b.height = h;
    b.frames.resize(n);
    b.pixels.assign(w*h*n, 80);
    for (int f = 0; f < n; ++f) {
        b.frames[f].blackLevel.fill(64);
        for (int y = 32; y < h; y += 48) for (int x = 32; x < w; x += 48)
            for (int j = -6; j <= 6; ++j) for (int i = -6; i <= 6; ++i)
                b.pixels[f*w*h + (y+j)*w + x+i+f] += uint16_t(500 * std::exp(-(i*i+j*j)/5.0));
    }
    b.pixels[5*w+5] = 1023;
    MemoryBudget budget(1000000);
    auto merged = Image<float>::allocate(budget, w, h);
    BurstStats stats;
    PlaneNoise noise;
    noise.b.fill(4);
    ASSERT_TRUE(stackSky(b, 0, noise, budget, *merged, stats).ok());
    EXPECT_EQ(stats.registered, n-1);
    EXPECT_GT(merged->data()[32*w+32], 390);
    EXPECT_NEAR(merged->data()[5*w+5], 16, 0.01);
}

TEST(BurstModes, AstroFallbackAndLimits) {
    edgecam::testing::SyntheticSpec spec;
    spec.flat = true; spec.noise = false; spec.frames = 5;
    auto burst = edgecam::testing::makeSyntheticBurst(spec);
    auto out = runPipeline(std::move(burst.input), nullptr, preset("astro"));
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const auto report = json::parse(out.reportJson);
    EXPECT_EQ(report["astro"]["registeredAlternates"], 0);
    EXPECT_FALSE(report["warnings"].empty());
    EXPECT_TRUE(out.gainMap && out.finished);
    auto params = preset("superres");
    EXPECT_LT(estimatePeakBytes(4096, 3072, 8, 0, params), 805306368u);
    EXPECT_LT(estimatePeakBytes(4096, 3072, 12, 0, preset("astro")), 805306368u);
    EXPECT_FALSE(applyParamsJson(R"({"reconstruction":"unknown"})", &params).ok());
    params.maxFrames = 2;
    EXPECT_FALSE(runPipeline(edgecam::testing::makeSyntheticBurst(spec).input, nullptr, params).status.ok());
}
}  // namespace
