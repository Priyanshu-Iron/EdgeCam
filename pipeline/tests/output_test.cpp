// Rotation and RGBA output (M3 spec 5.1 output.h): clockwise 0, 90, 180, 270; 90 and 270 swap the width and height of
// both the RGBA image and the gain map; any other angle gives an empty image.
#include <gtest/gtest.h>

#include <array>
#include <cstdint>
#include <vector>

#include "edgecam/output.h"
#include "edgecam/pipeline.h"

using namespace edgecam;

namespace {

// 3x2, every pixel distinct: in(x, y) = (10 x + y, 100 + 10 x + y, 200 + 10 x + y).
FinishedOutput sample() {
    FinishedOutput o;
    o.width = 3;
    o.height = 2;
    for (int y = 0; y < 2; ++y)
        for (int x = 0; x < 3; ++x)
            for (int c = 0; c < 3; ++c) o.rgb.push_back(uint8_t(100 * c + 10 * x + y));
    return o;
}

std::array<int, 4> rgbaAt(const RgbaImage& img, int x, int y) {
    const size_t i = (size_t(y) * size_t(img.width) + size_t(x)) * 4;
    return {img.rgba[i], img.rgba[i + 1], img.rgba[i + 2], img.rgba[i + 3]};
}

std::array<int, 4> inAt(int x, int y) { return {10 * x + y, 100 + 10 * x + y, 200 + 10 * x + y, 255}; }

}  // namespace

TEST(Output, RotateRgba) {
    const FinishedOutput in = sample();

    const RgbaImage r0 = toRotatedRgba(in, 0);
    ASSERT_EQ(r0.width, 3);
    ASSERT_EQ(r0.height, 2);
    ASSERT_EQ(r0.rgba.size(), size_t(3) * 2 * 4);
    for (int y = 0; y < 2; ++y)
        for (int x = 0; x < 3; ++x) EXPECT_EQ(rgbaAt(r0, x, y), inAt(x, y)) << x << "," << y;

    const RgbaImage r90 = toRotatedRgba(in, 90);   // out(x, y) = in(y, H - 1 - x), 2x3
    ASSERT_EQ(r90.width, 2);
    ASSERT_EQ(r90.height, 3);
    ASSERT_EQ(r90.rgba.size(), size_t(2) * 3 * 4);
    EXPECT_EQ(rgbaAt(r90, 1, 0), inAt(0, 0));
    for (int y = 0; y < 3; ++y)
        for (int x = 0; x < 2; ++x) EXPECT_EQ(rgbaAt(r90, x, y), inAt(y, 1 - x)) << x << "," << y;

    const RgbaImage r180 = toRotatedRgba(in, 180);   // out(x, y) = in(W - 1 - x, H - 1 - y)
    ASSERT_EQ(r180.width, 3);
    ASSERT_EQ(r180.height, 2);
    EXPECT_EQ(rgbaAt(r180, 2, 1), inAt(0, 0));
    for (int y = 0; y < 2; ++y)
        for (int x = 0; x < 3; ++x) EXPECT_EQ(rgbaAt(r180, x, y), inAt(2 - x, 1 - y)) << x << "," << y;

    const RgbaImage r270 = toRotatedRgba(in, 270);   // out(x, y) = in(W - 1 - y, x), 2x3
    ASSERT_EQ(r270.width, 2);
    ASSERT_EQ(r270.height, 3);
    EXPECT_EQ(rgbaAt(r270, 0, 2), inAt(0, 0));
    for (int y = 0; y < 3; ++y)
        for (int x = 0; x < 2; ++x) EXPECT_EQ(rgbaAt(r270, x, y), inAt(2 - y, x)) << x << "," << y;

    for (int d : {45, -90, 360, 1}) {
        const RgbaImage bad = toRotatedRgba(in, d);
        EXPECT_EQ(bad.width, 0) << d;
        EXPECT_EQ(bad.height, 0) << d;
        EXPECT_TRUE(bad.rgba.empty()) << d;
    }
    // An inconsistent image (pixel count not width x height x 3) is not read.
    FinishedOutput broken = in;
    broken.rgb.pop_back();
    EXPECT_TRUE(toRotatedRgba(broken, 0).rgba.empty());
}

TEST(Output, RotateGainMap) {
    GainMapOutput map;
    map.width = 1020;
    map.height = 764;
    map.ratioMax = 8;
    map.epsilonSdr = 0.01;
    map.epsilonHdr = 0.02;
    map.gamma = 1;
    for (int y = 0; y < map.height; ++y)
        for (int x = 0; x < map.width; ++x) map.values.push_back(uint8_t((x + 3 * y) % 256));
    auto in = [&](int x, int y) { return map.values[size_t(y) * size_t(map.width) + size_t(x)]; };

    const GainMapOutput r90 = rotateGainMap(map, 90);
    ASSERT_EQ(r90.width, 764);
    ASSERT_EQ(r90.height, 1020);
    ASSERT_EQ(r90.values.size(), map.values.size());
    EXPECT_EQ(r90.ratioMin, map.ratioMin);
    EXPECT_EQ(r90.ratioMax, map.ratioMax);
    EXPECT_EQ(r90.gamma, map.gamma);
    EXPECT_EQ(r90.epsilonSdr, map.epsilonSdr);
    EXPECT_EQ(r90.epsilonHdr, map.epsilonHdr);
    for (int y = 0; y < r90.height; y += 7)
        for (int x = 0; x < r90.width; x += 5)
            ASSERT_EQ(r90.values[size_t(y) * 764 + size_t(x)], in(y, 764 - 1 - x)) << x << "," << y;

    const GainMapOutput r270 = rotateGainMap(map, 270);
    ASSERT_EQ(r270.width, 764);
    ASSERT_EQ(r270.height, 1020);
    EXPECT_EQ(r270.values[size_t(1019) * 764 + 0], in(0, 0));   // out(0, W - 1) = in(0, 0)

    const GainMapOutput r180 = rotateGainMap(map, 180);
    ASSERT_EQ(r180.width, 1020);
    ASSERT_EQ(r180.height, 764);
    EXPECT_EQ(r180.values.back(), in(0, 0));

    const GainMapOutput r0 = rotateGainMap(map, 0);
    EXPECT_EQ(r0.values, map.values);
    EXPECT_EQ(r0.ratioMax, map.ratioMax);

    const GainMapOutput bad = rotateGainMap(map, 45);
    EXPECT_EQ(bad.width, 0);
    EXPECT_EQ(bad.height, 0);
    EXPECT_TRUE(bad.values.empty());
}

// RGBA and gain map rotated together keep the gain map at ceil(size / 4) of the RGBA image (review focus 3).
TEST(Output, RotatedSizesAgree) {
    FinishedOutput img;
    img.width = 10;
    img.height = 7;
    img.rgb.assign(size_t(10) * 7 * 3, 9);
    GainMapOutput map;
    map.width = 3;
    map.height = 2;
    map.values.assign(6, 1);
    for (int d : {0, 90, 180, 270}) {
        const RgbaImage r = toRotatedRgba(img, d);
        const GainMapOutput g = rotateGainMap(map, d);
        EXPECT_EQ(g.width, (r.width + 3) / 4) << d;
        EXPECT_EQ(g.height, (r.height + 3) / 4) << d;
    }
}
