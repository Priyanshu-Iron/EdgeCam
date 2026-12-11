// The Ultra HDR gain map (M3 spec 6.5): gainMapValue, hl_gain_map against a plain C++ reference, sizes and partial
// blocks, and the gain map from runPipeline (present, sized ceil(crop / 4), reported; absent when disabled).
#include <gtest/gtest.h>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstdint>
#include <functional>
#include <optional>
#include <random>
#include <string>
#include <utility>
#include <vector>

#include <nlohmann/json.hpp>

#include "edgecam/calibration.h"
#include "edgecam/output.h"
#include "edgecam/params.h"
#include "edgecam/pipeline.h"
#include "gain_map.h"
#include "memory.h"
#include "synthetic.h"

using namespace edgecam;
using namespace edgecam::testing;
using nlohmann::json;

namespace {

constexpr size_t kBudget = size_t(512) << 20;
constexpr double kE = 1.0 / 64;

double srgbInverse(double v) { return v <= 0.04045 ? v / 12.92 : std::pow((v + 0.055) / 1.055, 2.4); }

// Linear Y, full image, values from f.
Image<float> makeY(MemoryBudget& budget, int w, int h, const std::function<float(int, int)>& f) {
    std::optional<Image<float>> img = Image<float>::allocate(budget, w, h, 1);
    EXPECT_TRUE(img.has_value());
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) img->data()[size_t(y) * size_t(w) + size_t(x)] = f(x, y);
    return std::move(*img);
}

FinishedOutput makeSdr(int w, int h, const std::function<uint8_t(int, int, int)>& f) {
    FinishedOutput o;
    o.width = w;
    o.height = h;
    o.rgb.resize(size_t(w) * size_t(h) * 3);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            for (int c = 0; c < 3; ++c) o.rgb[(size_t(y) * size_t(w) + size_t(x)) * 3 + size_t(c)] = f(x, y, c);
    return o;
}

double displayedLuma(const FinishedOutput& sdr, int x, int y) {
    const uint8_t* p = &sdr.rgb[(size_t(y) * size_t(sdr.width) + size_t(x)) * 3];
    return 0.2126 * srgbInverse(p[0] / 255.0) + 0.7152 * srgbInverse(p[1] / 255.0) + 0.0722 * srgbInverse(p[2] / 255.0);
}

// The spec 6.5 definition, in double: block means of gain x Y (at the crop) and of the displayed luminance.
uint8_t referenceBlock(const Image<float>& y, double gain, int cropX, int cropY, const FinishedOutput& sdr,
                       const GainMapParams& p, int bx, int by) {
    const int d = p.downscale;
    double sumL = 0, sumS = 0;
    int n = 0;
    for (int yy = by * d; yy < std::min((by + 1) * d, sdr.height); ++yy)
        for (int xx = bx * d; xx < std::min((bx + 1) * d, sdr.width); ++xx) {
            sumL += gain * double(y.data()[size_t(yy + cropY) * size_t(y.width()) + size_t(xx + cropX)]);
            sumS += displayedLuma(sdr, xx, yy);
            ++n;
        }
    return gainMapValue(sumL / n, sumS / n, p.maxBoost, p.epsilon);
}

void expectMatchesReference(const Image<float>& y, double gain, int cropX, int cropY, const FinishedOutput& sdr,
                            const GainMapParams& p) {
    MemoryBudget budget(kBudget);
    GainMapOutput map;
    const Status s = computeGainMap(y, gain, cropX, cropY, sdr, p, budget, &map);
    ASSERT_TRUE(s.ok()) << s.message;
    const int gw = (sdr.width + p.downscale - 1) / p.downscale, gh = (sdr.height + p.downscale - 1) / p.downscale;
    ASSERT_EQ(map.width, gw);
    ASSERT_EQ(map.height, gh);
    ASSERT_EQ(map.values.size(), size_t(gw) * size_t(gh));
    int maxDiff = 0, nonZero = 0;
    for (int by = 0; by < gh; ++by)
        for (int bx = 0; bx < gw; ++bx) {
            const int ref = referenceBlock(y, gain, cropX, cropY, sdr, p, bx, by);
            const int got = map.values[size_t(by) * size_t(gw) + size_t(bx)];
            maxDiff = std::max(maxDiff, std::abs(ref - got));
            nonZero += got > 0;
        }
    EXPECT_LE(maxDiff, 1);
    EXPECT_GT(nonZero, 0);   // the data exercises the boost, not only the clamp at 1
    EXPECT_EQ(map.ratioMin, 1.0);
    EXPECT_EQ(map.ratioMax, p.maxBoost);
    EXPECT_EQ(map.gamma, 1.0);
    EXPECT_EQ(map.epsilonSdr, p.epsilon);
    EXPECT_EQ(map.epsilonHdr, p.epsilon);
}

json reportOf(const PipelineOutput& out) {
    json r = json::parse(out.reportJson, nullptr, false);
    EXPECT_FALSE(r.is_discarded()) << out.reportJson;
    return r;
}

}  // namespace

TEST(GainMap, Values) {
    EXPECT_EQ(gainMapValue(1 - kE, 0.25 - kE, 4, kE), 255);
    EXPECT_EQ(gainMapValue(0.5 - kE, 0.25 - kE, 4, kE), 128);   // 127.5 rounds half away from zero
    EXPECT_EQ(gainMapValue(0.1, 0.2, 4, kE), 0);
    EXPECT_EQ(gainMapValue(8 - kE, 1 - kE, 4, kE), 255);         // clamped at maxBoost
    EXPECT_EQ(gainMapValue(0.3, 0.3, 4, kE), 0);
}

TEST(GainMap, GeneratorMatchesReference) {
    MemoryBudget budget(kBudget);
    std::mt19937 rng(7);
    std::uniform_real_distribution<float> scene(0.f, 6.f);
    std::uniform_int_distribution<int> code(0, 255);
    const FinishedOutput sdr = makeSdr(64, 48, [&](int, int, int) { return uint8_t(code(rng)); });
    GainMapParams p;

    // The brief's case: Y at crop size, gain 1.
    const Image<float> y = makeY(budget, 64, 48, [&](int, int) { return scene(rng); });
    expectMatchesReference(y, 1.0, 0, 0, sdr, p);

    // Ruling P3: the full-size, pre-gain Y with the gain and the crop origin as inputs, and a downscale with partial
    // blocks on both edges (64 / 3, 48 / 5).
    const Image<float> full = makeY(budget, 70, 54, [&](int, int) { return scene(rng) / 1.5f; });
    expectMatchesReference(full, 1.5, 3, 4, sdr, p);
    GainMapParams odd = p;
    odd.downscale = 3;
    odd.maxBoost = 8;
    expectMatchesReference(full, 1.5, 3, 4, sdr, odd);
    odd.downscale = 5;
    expectMatchesReference(full, 1.5, 6, 2, sdr, odd);
}

TEST(GainMap, Sizes) {
    GainMapParams p;
    {
        MemoryBudget budget(kBudget);
        const Image<float> y = makeY(budget, 4080, 3056, [](int, int) { return 0.5f; });
        const FinishedOutput sdr = makeSdr(4080, 3056, [](int, int, int) { return uint8_t(128); });
        GainMapOutput map;
        ASSERT_TRUE(computeGainMap(y, 1.0, 0, 0, sdr, p, budget, &map).ok());
        EXPECT_EQ(map.width, 1020);
        EXPECT_EQ(map.height, 764);
        EXPECT_EQ(map.values.size(), size_t(1020) * 764);
    }
    // 10x7: 3x2 blocks; block (2, 1) holds pixels x 8..9, y 4..6 (2x3) and averages only those.
    MemoryBudget budget(kBudget);
    const Image<float> y = makeY(budget, 10, 7, [](int x, int yy) { return x >= 8 && yy >= 4 ? 0.3f + 0.1f * float(x - 8 + yy - 4) : 5.f; });
    const FinishedOutput sdr = makeSdr(10, 7, [](int x, int yy, int c) { return x >= 8 && yy >= 4 ? uint8_t(40 + 10 * c + x + yy) : uint8_t(255); });
    GainMapOutput map;
    ASSERT_TRUE(computeGainMap(y, 1.0, 0, 0, sdr, p, budget, &map).ok());
    ASSERT_EQ(map.width, 3);
    ASSERT_EQ(map.height, 2);
    double sumL = 0, sumS = 0;
    for (int yy = 4; yy < 7; ++yy)
        for (int x = 8; x < 10; ++x) {
            sumL += double(y.data()[size_t(yy) * 10 + size_t(x)]);
            sumS += displayedLuma(sdr, x, yy);
        }
    const uint8_t expected = gainMapValue(sumL / 6, sumS / 6, p.maxBoost, p.epsilon);
    EXPECT_GT(expected, 0);
    EXPECT_LE(std::abs(int(map.values[1 * 3 + 2]) - int(expected)), 1);
    EXPECT_EQ(budget.current(), size_t(10) * 7 * 4);   // only the caller's Y: the map's bytes were released
}

TEST(GainMap, RefusesBadInput) {
    MemoryBudget budget(kBudget);
    const Image<float> y = makeY(budget, 16, 16, [](int, int) { return 0.5f; });
    const FinishedOutput sdr = makeSdr(12, 12, [](int, int, int) { return uint8_t(100); });
    GainMapParams p;
    GainMapOutput map;
    EXPECT_EQ(computeGainMap(y, 1.0, 5, 0, sdr, p, budget, &map).code, StatusCode::kInvalidInput);   // crop outside Y
    EXPECT_EQ(computeGainMap(y, 0.0, 0, 0, sdr, p, budget, &map).code, StatusCode::kInvalidInput);   // gain
    p.downscale = 0;
    EXPECT_EQ(computeGainMap(y, 1.0, 0, 0, sdr, p, budget, &map).code, StatusCode::kInvalidInput);
    p = GainMapParams{};
    p.maxBoost = 1;
    EXPECT_EQ(computeGainMap(y, 1.0, 0, 0, sdr, p, budget, &map).code, StatusCode::kInvalidInput);
    p = GainMapParams{};
    MemoryBudget tight(size_t(16) * 16 * 4 + 8);   // Y fits, the 3x3 map does not
    const Image<float> y2 = makeY(tight, 16, 16, [](int, int) { return 0.5f; });
    EXPECT_EQ(computeGainMap(y2, 1.0, 0, 0, sdr, p, tight, &map).code, StatusCode::kBudgetExceeded);
    EXPECT_TRUE(map.values.empty());
}

// An 8-frame burst whose scene is 3 stops under white, with a region at 0.9 of white: the finish clips or compresses the
// region in the SDR image, so the gain map boosts it.
TEST(GainMap, EndToEnd) {
    SyntheticSpec spec;
    spec.width = 512;
    spec.height = 384;
    spec.frames = 8;
    spec.textured = true;
    spec.meanDn = (1023.0 - 64.0) / 8;   // 3 stops under
    const std::string dir = writeSyntheticCalibration(spec, makeTempDir("gain_map_end_to_end"));
    CalibrationLoad load = loadCalibration(dir);
    ASSERT_EQ(load.error, CalibrationError::kNone) << load.message;
    const Calibration cal = *load.calibration;

    auto burst = [&] {
        SyntheticBurst b = makeSyntheticBurst(spec);
        const size_t frameSize = size_t(spec.width) * size_t(spec.height);
        const uint16_t bright = uint16_t(std::lround(64 + 0.9 * (1023 - 64)));
        for (size_t f = 0; f < b.input.frames.size(); ++f)
            for (int y = 128; y < 256; ++y)
                for (int x = 160; x < 352; ++x) b.input.pixels[f * frameSize + size_t(y) * size_t(spec.width) + size_t(x)] = bright;
        return b;
    };

    const ModeParams params;
    PipelineOutput out = runPipeline(std::move(burst().input), &cal, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    ASSERT_TRUE(out.finished.has_value());
    ASSERT_TRUE(out.gainMap.has_value());
    EXPECT_EQ(out.gainMap->width, (out.finished->width + 3) / 4);
    EXPECT_EQ(out.gainMap->height, (out.finished->height + 3) / 4);
    EXPECT_EQ(out.gainMap->values.size(), size_t(out.gainMap->width) * size_t(out.gainMap->height));
    EXPECT_EQ(out.gainMap->ratioMin, 1.0);
    EXPECT_EQ(out.gainMap->ratioMax, 4.0);
    EXPECT_EQ(out.gainMap->gamma, 1.0);
    EXPECT_EQ(out.gainMap->epsilonSdr, kE);
    EXPECT_EQ(out.gainMap->epsilonHdr, kE);
    const json r = reportOf(out);
    EXPECT_EQ(r["gainMap"]["enabled"], true);
    EXPECT_EQ(r["gainMap"]["width"], out.gainMap->width);
    EXPECT_EQ(r["gainMap"]["height"], out.gainMap->height);
    EXPECT_EQ(r["gainMap"]["maxBoost"], 4.0);
    const double boosted = r["gainMap"]["fractionBoosted"].get<double>();
    EXPECT_GT(boosted, 0.0);
    EXPECT_LE(boosted, 1.0);
    size_t above = 0;
    for (uint8_t v : out.gainMap->values) above += v > 0;
    EXPECT_DOUBLE_EQ(boosted, double(above) / double(out.gainMap->values.size()));
    // The bright region's blocks (crop origin 8, 8) are boosted.
    const int gx = (256 - 8) / 4, gy = (192 - 8) / 4;
    EXPECT_GT(out.gainMap->values[size_t(gy) * size_t(out.gainMap->width) + size_t(gx)], 0);
    EXPECT_GE(r["timingsMs"]["gainMap"].get<double>(), 0.0);
    EXPECT_EQ(r["estimatedPeakBytes"].get<size_t>(), estimatePeakBytes(512, 384, 8, 0, params));
    EXPECT_LE(r["trackedPeakBytes"].get<size_t>(), r["estimatedPeakBytes"].get<size_t>());

    ModeParams off = params;
    ASSERT_TRUE(applyParamsJson(R"({"gainMap":{"enabled":false}})", &off).ok());
    const PipelineOutput outOff = runPipeline(std::move(burst().input), &cal, off);
    ASSERT_TRUE(outOff.status.ok()) << outOff.status.message;
    EXPECT_FALSE(outOff.gainMap.has_value());
    const json rOff = reportOf(outOff);
    EXPECT_EQ(rOff["gainMap"]["enabled"], false);
    EXPECT_TRUE(rOff["gainMap"]["width"].is_null());
    EXPECT_EQ(rOff["timingsMs"]["gainMap"], 0.0);
    // The gain map does not change the SDR image.
    ASSERT_TRUE(outOff.finished.has_value());
    EXPECT_TRUE(outOff.finished->rgb == out.finished->rgb);

    // No finished image: no gain map either.
    ModeParams linearOnly = params;
    linearOnly.produceFinished = false;
    const PipelineOutput outLin = runPipeline(std::move(burst().input), &cal, linearOnly);
    ASSERT_TRUE(outLin.status.ok()) << outLin.status.message;
    EXPECT_FALSE(outLin.gainMap.has_value());
    EXPECT_TRUE(reportOf(outLin)["gainMap"]["width"].is_null());
}
