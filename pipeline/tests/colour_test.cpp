// White balance and colour matrices (spec 6.6 steps 3 and 5, D10).
#include <gtest/gtest.h>

#include <array>
#include <cmath>

#include "colour.h"
#include "synthetic.h"

namespace edgecam {
namespace {

using Mat3 = std::array<double, 9>;

// The spec's XYZ (D50) to linear sRGB matrix (Bradford-adapted), D10.
constexpr Mat3 kXyzD50ToSrgb = {3.1338561, -1.6168667, -0.4906146, -0.9787684, 1.9161415, 0.0334540,
                                0.0719453, -0.2289914, 1.4052427};
constexpr std::array<double, 3> kXyzD65 = {0.95047, 1.0, 1.08883};
constexpr std::array<double, 3> kXyzA = {1.09850, 1.0, 0.35585};

Mat3 mul(const Mat3& a, const Mat3& b) {
    Mat3 r{};
    for (int i = 0; i < 3; ++i)
        for (int j = 0; j < 3; ++j)
            for (int k = 0; k < 3; ++k) r[size_t(3 * i + j)] += a[size_t(3 * i + k)] * b[size_t(3 * k + j)];
    return r;
}

std::array<float, 3> neutralFrom(const Mat3& cm, const std::array<double, 3>& xyz) {
    std::array<double, 3> c{};
    for (int i = 0; i < 3; ++i)
        for (int k = 0; k < 3; ++k) c[size_t(i)] += cm[size_t(3 * i + k)] * xyz[size_t(k)];
    return {float(c[0] / c[1]), 1.0f, float(c[2] / c[1])};
}

// Plausible camera matrices (made up, not the device's). Illuminant 1 = D65 (21), illuminant 2 = A (17), the order
// the real DNGs use.
DngColorInfo deviceLikeDng() {
    DngColorInfo d;
    d.colorMatrix1 = Mat3{0.9093, -0.3138, -0.0632, -0.4486, 1.2245, 0.2396, -0.0748, 0.1626, 0.5838};
    d.colorMatrix2 = Mat3{1.4176, -0.7228, -0.0612, -0.3628, 1.1342, 0.2558, -0.0233, 0.1171, 0.4966};
    d.forwardMatrix1 = Mat3{0.4705, 0.3640, 0.1297, 0.2271, 0.8136, -0.0407, 0.0298, -0.2133, 1.0085};
    d.forwardMatrix2 = Mat3{0.5413, 0.2163, 0.2066, 0.2771, 0.6493, 0.0736, 0.1035, -0.5130, 1.2346};
    d.calibrationIlluminant1 = 21;
    d.calibrationIlluminant2 = 17;
    return d;
}

TEST(Colour, WhiteBalanceFromNeutral) {
    FrameMetadata ref;
    ref.neutral = {0.5f, 1.0f, 0.8f};
    ref.colorTransform = std::array<float, 9>{1, 0, 0, 0, 1, 0, 0, 0, 1};
    ColourSetup c;
    ASSERT_TRUE(colourFor(ref, DngColorInfo{}, Cfa::kGBRG, &c).ok());
    const std::array<float, 4> expected = {1.0f, 1.25f, 2.0f, 1.0f};   // G, B, R, G
    for (int p = 0; p < 4; ++p) EXPECT_NEAR(c.wbPerPosition[size_t(p)], expected[size_t(p)], 1e-6) << "position " << p;

    ASSERT_TRUE(colourFor(ref, DngColorInfo{}, Cfa::kRGGB, &c).ok());
    const std::array<float, 4> rggb = {2.0f, 1.0f, 1.0f, 1.25f};
    for (int p = 0; p < 4; ++p) EXPECT_NEAR(c.wbPerPosition[size_t(p)], rggb[size_t(p)], 1e-6) << "position " << p;
}

TEST(Colour, RefusesBadNeutral) {
    FrameMetadata ref;
    ref.neutral = {0.5f, 0.0f, 0.8f};
    ColourSetup c;
    const Status s = colourFor(ref, deviceLikeDng(), Cfa::kGBRG, &c);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("neutral"), std::string::npos) << s.message;
}

// Carried from the Task 3 review: the synthetic burst's neutral must match its colour gains (R 1.0, G 0.8, B 0.6),
// so white balance turns its grey scene grey: wb(p) * gain(colour of p) is the same at every CFA position.
TEST(Colour, SyntheticNeutralMatchesSyntheticGains) {
    testing::SyntheticSpec spec;
    spec.width = 32;
    spec.height = 32;
    spec.frames = 1;
    const testing::SyntheticBurst burst = testing::makeSyntheticBurst(spec);
    ColourSetup c;
    ASSERT_TRUE(colourFor(burst.input.frames[0], burst.input.color, spec.cfa, &c).ok());
    const std::array<double, 4> gainGbrg = {0.8, 0.6, 1.0, 0.8};   // G, B, R, G
    for (int p = 0; p < 4; ++p) EXPECT_NEAR(c.wbPerPosition[size_t(p)] * gainGbrg[size_t(p)], 0.8, 1e-6) << "position " << p;
}

TEST(Colour, ColorTransformUsed) {
    FrameMetadata ref;
    ref.neutral = {0.5f, 1.0f, 0.8f};
    const std::array<float, 9> m = {1.5f, -0.3f, -0.2f, -0.1f, 1.4f, -0.3f, 0.05f, -0.45f, 1.4f};
    ref.colorTransform = m;
    ColourSetup c;
    ASSERT_TRUE(colourFor(ref, deviceLikeDng(), Cfa::kGBRG, &c).ok());
    EXPECT_EQ(c.ccm, m);
    EXPECT_EQ(c.source, "colorTransform");
}

TEST(Colour, ForwardMatrixFallback) {
    const DngColorInfo dng = deviceLikeDng();
    FrameMetadata ref;   // no colorTransform

    // Daylight neutral: weight 1, FM1.
    ref.neutral = neutralFrom(*dng.colorMatrix1, kXyzD65);
    ColourSetup c;
    ASSERT_TRUE(colourFor(ref, dng, Cfa::kGBRG, &c).ok());
    EXPECT_EQ(c.source, "dng-forward-matrix");
    const Mat3 expect1 = mul(kXyzD50ToSrgb, *dng.forwardMatrix1);
    for (int i = 0; i < 9; ++i) EXPECT_NEAR(c.ccm[size_t(i)], expect1[size_t(i)], 1e-3) << "D65 element " << i;

    // Tungsten neutral: weight 0, FM2.
    ref.neutral = neutralFrom(*dng.colorMatrix2, kXyzA);
    ASSERT_TRUE(colourFor(ref, dng, Cfa::kGBRG, &c).ok());
    const Mat3 expect2 = mul(kXyzD50ToSrgb, *dng.forwardMatrix2);
    for (int i = 0; i < 9; ++i) EXPECT_NEAR(c.ccm[size_t(i)], expect2[size_t(i)], 1e-3) << "A element " << i;

    // Illuminants listed the other way round give the same answer.
    DngColorInfo swapped;
    swapped.colorMatrix1 = dng.colorMatrix2;
    swapped.colorMatrix2 = dng.colorMatrix1;
    swapped.forwardMatrix1 = dng.forwardMatrix2;
    swapped.forwardMatrix2 = dng.forwardMatrix1;
    swapped.calibrationIlluminant1 = 17;
    swapped.calibrationIlluminant2 = 21;
    ASSERT_TRUE(colourFor(ref, swapped, Cfa::kGBRG, &c).ok());
    for (int i = 0; i < 9; ++i) EXPECT_NEAR(c.ccm[size_t(i)], expect2[size_t(i)], 1e-3) << "swapped A element " << i;

    // No matrices at all.
    const Status s = colourFor(ref, DngColorInfo{}, Cfa::kGBRG, &c);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("no colour matrix"), std::string::npos) << s.message;
}

}  // namespace
}  // namespace edgecam
