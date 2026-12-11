// Linear finish (spec 6.6 steps 1 to 5): normalise, shading, white balance with the highlight clamp, Malvar, He and
// Cutler 2004 demosaic with mirrored edges, colour matrix with the negative clamp; and the shading decision (M1 6.4).
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <optional>
#include <random>
#include <vector>

#include "colour.h"
#include "edgecam/calibration.h"
#include "edgecam/pipeline.h"
#include "finish.h"
#include "memory.h"
#include "testdata.h"

using namespace edgecam;

namespace {

constexpr size_t kBudget = size_t(64) << 20;
constexpr float kBlack = 64.f, kWhite = 1023.f, kSpan = kWhite - kBlack;

int cfaColour(Cfa cfa, int x, int y) {   // 0 R, 1 G, 2 B
    static constexpr int kPat[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
    return kPat[static_cast<int>(cfa)][(y & 1) * 2 + (x & 1)];
}

FrameMetadata refFrame(std::array<float, 3> neutral = {1, 1, 1}) {
    FrameMetadata m;
    m.blackLevel = {kBlack, kBlack, kBlack, kBlack};
    m.whiteLevel = int(kWhite);
    m.neutral = neutral;
    return m;
}

ColourSetup identityColour() {
    ColourSetup c;
    c.wbPerPosition = {1, 1, 1, 1};
    c.ccm = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    c.source = "colorTransform";
    return c;
}

Image<float> makeMerged(MemoryBudget& budget, int w, int h, const std::vector<float>& values) {
    std::optional<Image<float>> img = Image<float>::allocate(budget, w, h, 1);
    EXPECT_TRUE(img.has_value());
    std::copy(values.begin(), values.end(), img->data());
    return std::move(*img);
}

Image<float> makeRgb(MemoryBudget& budget, int w, int h) {
    std::optional<Image<float>> img = Image<float>::allocate(budget, w, h, 3);
    EXPECT_TRUE(img.has_value());
    return std::move(*img);
}

float at(const Image<float>& rgb, int x, int y, int c) {
    return rgb.data()[(size_t(c) * size_t(rgb.height()) + size_t(y)) * size_t(rgb.width()) + size_t(x)];
}

// ---- Plain C++ Malvar, He and Cutler (2004) reference ----

// Mirror about the edge sample without repeating it (keeps the CFA phase): -1 -> 1, w -> w - 2.
int mirror(int i, int n) {
    if (i < 0) return -i;
    if (i >= n) return 2 * (n - 1) - i;
    return i;
}

// Output (x, y, c) planar, linear camera RGB of a mosaic m (already normalised and white balanced), clamped at 0.
std::vector<float> malvarReference(const std::vector<float>& m, int w, int h, Cfa cfa) {
    auto v = [&](int x, int y) { return double(m[size_t(mirror(y, h)) * size_t(w) + size_t(mirror(x, w))]); };
    std::vector<float> out(size_t(w) * size_t(h) * 3);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            const double c = v(x, y);
            const double axial1 = v(x - 1, y) + v(x + 1, y) + v(x, y - 1) + v(x, y + 1);
            const double h2 = v(x - 2, y) + v(x + 2, y), v2 = v(x, y - 2) + v(x, y + 2);
            const double h1 = v(x - 1, y) + v(x + 1, y), v1 = v(x, y - 1) + v(x, y + 1);
            const double diag = v(x - 1, y - 1) + v(x + 1, y - 1) + v(x - 1, y + 1) + v(x + 1, y + 1);
            // The paper's filters, coefficients in eighths.
            const double gAtRb = (4 * c + 2 * axial1 - (h2 + v2)) / 8;
            const double rowNeighbour = (5 * c + 4 * h1 - h2 + 0.5 * v2 - diag) / 8;   // colour of the row neighbours
            const double colNeighbour = (5 * c + 4 * v1 - v2 + 0.5 * h2 - diag) / 8;   // colour of the column neighbours
            const double opposite = (6 * c + 2 * diag - 1.5 * (h2 + v2)) / 8;          // R at B, B at R
            double rgb[3];
            const int site = cfaColour(cfa, x, y);
            if (site == 1) {
                const int rowColour = cfaColour(cfa, x + 1, y);
                rgb[1] = c;
                rgb[rowColour] = rowNeighbour;
                rgb[2 - rowColour] = colNeighbour;
            } else {
                rgb[site] = c;
                rgb[1] = gAtRb;
                rgb[2 - site] = opposite;
            }
            for (int k = 0; k < 3; ++k)
                out[(size_t(k) * size_t(h) + size_t(y)) * size_t(w) + size_t(x)] = float(std::max(0.0, rgb[k]));
        }
    return out;
}

// Gain of the M1 shading map at raw pixel (x, y) (M1 spec 6.3), computed independently of the pipeline.
double shadingGain(const ShadingCalibration& s, int width, int height, int x, int y) {
    const int p = (y & 1) * 2 + (x & 1);
    const int pw = width / 2, ph = height / 2;
    const double gx = double(x / 2) * (s.gridWidth - 1) / (pw - 1), gy = double(y / 2) * (s.gridHeight - 1) / (ph - 1);
    const int x0 = std::min(int(std::floor(gx)), s.gridWidth - 2), y0 = std::min(int(std::floor(gy)), s.gridHeight - 2);
    const double fx = gx - x0, fy = gy - y0;
    auto g = [&](int ix, int iy) { return double(s.gains[size_t((iy * s.gridWidth + ix) * 4 + p)]); };
    return (1 - fy) * ((1 - fx) * g(x0, y0) + fx * g(x0 + 1, y0)) + fy * ((1 - fx) * g(x0, y0 + 1) + fx * g(x0 + 1, y0 + 1));
}

// ---- Tests ----

TEST(FinishLinear, GreyStaysGrey) {
    const int w = 64, h = 48;
    const std::array<float, 3> neutral = {0.5f, 1.0f, 0.8f};
    for (Cfa cfa : {Cfa::kRGGB, Cfa::kGBRG}) {
        std::vector<float> bayer(size_t(w) * h);
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) bayer[size_t(y) * w + x] = neutral[size_t(cfaColour(cfa, x, y))] * 300.f;
        FrameMetadata ref = refFrame(neutral);
        ref.colorTransform = std::array<float, 9>{1.2f, -0.1f, -0.1f, -0.05f, 1.1f, -0.05f, 0.0f, -0.3f, 1.3f};
        ColourSetup colour;
        ASSERT_TRUE(colourFor(ref, DngColorInfo{}, cfa, &colour).ok());
        MemoryBudget budget(kBudget);
        Image<float> merged = makeMerged(budget, w, h, bayer);
        Image<float> rgb = makeRgb(budget, w, h);
        const ShadingDecision shading = shadingFor(nullptr);
        const Status s = finishLinear(merged, ref, cfa, colour, nullptr, shading, FinishParams{}, &rgb);
        ASSERT_TRUE(s.ok()) << s.message;
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                const float r = at(rgb, x, y, 0), g = at(rgb, x, y, 1), b = at(rgb, x, y, 2);
                ASSERT_NEAR(r, g, 1e-4) << x << "," << y;
                ASSERT_NEAR(b, g, 1e-4) << x << "," << y;
                ASSERT_NEAR(g, 300.f / kSpan, 1e-4) << x << "," << y;
            }
    }
}

TEST(FinishLinear, ClippedHighlightsStayNeutral) {
    const int w = 32, h = 24;
    const Cfa cfa = Cfa::kGBRG;
    FrameMetadata ref = refFrame({0.5f, 1.0f, 0.8f});
    ref.colorTransform = std::array<float, 9>{1.2f, -0.1f, -0.1f, -0.05f, 1.1f, -0.05f, 0.0f, -0.3f, 1.3f};
    ColourSetup colour;
    ASSERT_TRUE(colourFor(ref, DngColorInfo{}, cfa, &colour).ok());
    MemoryBudget budget(kBudget);
    Image<float> merged = makeMerged(budget, w, h, std::vector<float>(size_t(w) * h, kSpan));   // every site at white
    Image<float> rgb = makeRgb(budget, w, h);
    const Status s = finishLinear(merged, ref, cfa, colour, nullptr, shadingFor(nullptr), FinishParams{}, &rgb);
    ASSERT_TRUE(s.ok()) << s.message;
    for (int c = 0; c < 3; ++c)
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) ASSERT_NEAR(at(rgb, x, y, c), 1.0f, 1e-5) << x << "," << y << " c " << c;
}

TEST(FinishLinear, MalvarMatchesReference) {
    const int w = 64, h = 48;
    std::mt19937 rng(7);
    std::uniform_real_distribution<float> uni(0.f, kSpan);
    std::vector<float> bayer(size_t(w) * h);
    for (float& v : bayer) v = uni(rng);
    std::vector<float> normalised(bayer.size());
    for (size_t i = 0; i < bayer.size(); ++i) normalised[i] = bayer[i] / kSpan;
    for (Cfa cfa : {Cfa::kRGGB, Cfa::kGRBG, Cfa::kGBRG, Cfa::kBGGR}) {
        MemoryBudget budget(kBudget);
        Image<float> merged = makeMerged(budget, w, h, bayer);
        Image<float> rgb = makeRgb(budget, w, h);
        const Status s = finishLinear(merged, refFrame(), cfa, identityColour(), nullptr, shadingFor(nullptr), FinishParams{}, &rgb);
        ASSERT_TRUE(s.ok()) << s.message;
        const std::vector<float> expected = malvarReference(normalised, w, h, cfa);
        int bad = 0;
        for (int c = 0; c < 3; ++c)
            for (int y = 0; y < h; ++y)
                for (int x = 0; x < w; ++x) {
                    const float e = expected[(size_t(c) * h + y) * w + x];
                    if (std::abs(at(rgb, x, y, c) - e) > 1e-5f && bad++ < 5)
                        ADD_FAILURE() << "cfa " << int(cfa) << " (" << x << "," << y << ") c " << c << ": " << at(rgb, x, y, c)
                                      << " expected " << e;
                }
        EXPECT_EQ(bad, 0) << "cfa " << int(cfa);
    }
}

TEST(FinishLinear, ShadingFlattensVignette) {
    const CalibrationLoad load = loadCalibration(edgecam::test::testdataDir() + "/calibration_v1/0");
    ASSERT_EQ(load.error, CalibrationError::kNone) << load.message;
    Calibration cal = *load.calibration;
    ASSERT_EQ(cal.sensor.width, 64);
    ASSERT_EQ(cal.sensor.height, 48);
    ASSERT_EQ(cal.shading.status, "measured");
    ASSERT_EQ(cal.shading.rawShadingApplied, std::optional<bool>(false));
    const int w = 64, h = 48;
    const Cfa cfa = Cfa::kGBRG;

    std::vector<float> bayer(size_t(w) * h);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) bayer[size_t(y) * w + x] = float(300.0 / shadingGain(cal.shading, w, h, x, y));

    const ShadingDecision decision = shadingFor(&cal);
    EXPECT_TRUE(decision.apply);
    EXPECT_EQ(decision.reason, "raw not shaded: gain map applied");

    auto spread = [&](const ShadingDecision& d) {
        MemoryBudget budget(kBudget);
        Image<float> merged = makeMerged(budget, w, h, bayer);
        Image<float> rgb = makeRgb(budget, w, h);
        const Status s = finishLinear(merged, refFrame(), cfa, identityColour(), &cal, d, FinishParams{}, &rgb);
        EXPECT_TRUE(s.ok()) << s.message;
        float lo = 1e9f, hi = -1e9f;
        for (int c = 0; c < 3; ++c)
            for (int y = 0; y < h; ++y)
                for (int x = 0; x < w; ++x) {
                    lo = std::min(lo, at(rgb, x, y, c));
                    hi = std::max(hi, at(rgb, x, y, c));
                }
        return std::array<float, 2>{lo, hi};
    };
    const std::array<float, 2> shaded = spread(decision);
    const float level = 300.f / kSpan;
    EXPECT_LT((shaded[1] - shaded[0]) / level, 0.01f) << "min " << shaded[0] << " max " << shaded[1];
    EXPECT_NEAR((shaded[0] + shaded[1]) / 2, level, 0.01f * level);
    // Without the gain map the same frame is clearly vignetted (the test is not vacuous).
    const std::array<float, 2> unshaded = spread(ShadingDecision{false, "shading skipped"});
    EXPECT_GT((unshaded[1] - unshaded[0]) / level, 0.1f);

    // The store says the RAW is already shaded: no gain map.
    cal.shading.rawShadingApplied = true;
    const ShadingDecision already = shadingFor(&cal);
    EXPECT_FALSE(already.apply);
    EXPECT_EQ(already.reason, "raw already shaded");
}

TEST(FinishLinear, ShadingDecisionReasons) {
    EXPECT_EQ(shadingFor(nullptr).reason, "no calibration");
    EXPECT_FALSE(shadingFor(nullptr).apply);
    Calibration cal;
    cal.shading.status = "skipped";
    EXPECT_EQ(shadingFor(&cal).reason, "shading skipped");
    EXPECT_FALSE(shadingFor(&cal).apply);
    cal.shading.status = "inconclusive";
    EXPECT_EQ(shadingFor(&cal).reason, "shading inconclusive");
    EXPECT_FALSE(shadingFor(&cal).apply);
    // Measured, but the store does not say whether the RAW is shaded: never apply.
    cal.shading.status = "measured";
    cal.shading.rawShadingApplied.reset();
    EXPECT_FALSE(shadingFor(&cal).apply);
    EXPECT_EQ(shadingFor(&cal).reason, "shading inconclusive");
}

TEST(FinishLinear, RefusesBadInput) {
    const int w = 32, h = 24;
    MemoryBudget budget(kBudget);
    Image<float> merged = makeMerged(budget, w, h, std::vector<float>(size_t(w) * h, 100.f));
    Image<float> rgb = makeRgb(budget, w, h);
    Image<float> wrongRgb = makeRgb(budget, w - 2, h);
    const FrameMetadata ref = refFrame();
    EXPECT_EQ(finishLinear(merged, ref, Cfa::kGBRG, identityColour(), nullptr, shadingFor(nullptr), FinishParams{}, nullptr).code,
              StatusCode::kInvalidInput);
    EXPECT_EQ(finishLinear(merged, ref, Cfa::kGBRG, identityColour(), nullptr, shadingFor(nullptr), FinishParams{}, &wrongRgb).code,
              StatusCode::kInvalidInput);
    FrameMetadata badWhite = ref;
    badWhite.whiteLevel = 64;
    EXPECT_EQ(finishLinear(merged, badWhite, Cfa::kGBRG, identityColour(), nullptr, shadingFor(nullptr), FinishParams{}, &rgb).code,
              StatusCode::kInvalidInput);
    // Applying shading needs a calibration with a measured gain map of the frame's size.
    EXPECT_EQ(finishLinear(merged, ref, Cfa::kGBRG, identityColour(), nullptr, ShadingDecision{true, "x"}, FinishParams{}, &rgb).code,
              StatusCode::kInvalidInput);
    const CalibrationLoad load = loadCalibration(edgecam::test::testdataDir() + "/calibration_v1/0");
    ASSERT_EQ(load.error, CalibrationError::kNone) << load.message;
    const Status s = finishLinear(merged, ref, Cfa::kGBRG, identityColour(), &*load.calibration, shadingFor(&*load.calibration),
                                  FinishParams{}, &rgb);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput) << "64x48 gain map on a 32x24 frame";
    FinishParams strength;
    strength.shadingStrength = -1;
    EXPECT_EQ(finishLinear(merged, ref, Cfa::kGBRG, identityColour(), nullptr, shadingFor(nullptr), strength, &rgb).code,
              StatusCode::kInvalidInput);
}

}  // namespace
