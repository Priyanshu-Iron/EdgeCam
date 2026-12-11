#include "hot_pixels.h"

#include <gtest/gtest.h>

#include <filesystem>
#include <set>
#include <utility>

#include "noise_model.h"
#include "testdata.h"

using namespace edgecam;

namespace {

Calibration fixture() {
    const auto dir = std::filesystem::path(test::testdataDir()) / "calibration_v1" / "0";
    CalibrationLoad l = loadCalibration(dir.string());
    EXPECT_EQ(l.error, CalibrationError::kNone) << l.message;
    return *l.calibration;
}

std::set<std::pair<int, int>> active(const Calibration& c, int iso, int64_t exposureNs) {
    FrameMetadata f;
    f.iso = iso; f.exposureNs = exposureNs; f.whiteLevel = 1023; f.blackLevel = {64, 64, 64, 64};
    PlaneNoise n;
    EXPECT_TRUE(noiseFor(&c, f, &n).ok());
    std::set<std::pair<int, int>> s;
    for (const HotPixel& h : activeHotPixels(c, n, iso, exposureNs)) s.insert({h.x, h.y});
    return s;
}

}  // namespace

TEST(HotPixel, HotPixelPredicate) {
    const Calibration c = fixture();
    ASSERT_EQ(c.hotPixels.size(), 3u);
    const std::set<std::pair<int, int>> two{{5, 7}, {63, 47}};
    EXPECT_EQ(active(c, 1600, 10'000'000), two);
    std::set<std::pair<int, int>> all;
    for (const HotPixel& h : c.hotPixels) all.insert({h.x, h.y});
    EXPECT_EQ(active(c, 1600, 1'000'000'000), all);
    EXPECT_EQ(active(c, 100, 10'000'000), (std::set<std::pair<int, int>>{{5, 7}}));
}

TEST(HotPixel, HotPixelCorrection) {
    const int w = 16, h = 16, frames = 3;
    std::vector<uint16_t> px(static_cast<size_t>(w) * h * frames, 100);
    auto at = [&](int f, int x, int y) -> uint16_t& { return px[(static_cast<size_t>(f) * h + y) * w + x]; };
    for (int f = 0; f < frames; ++f) {
        at(f, 6, 8) = 90; at(f, 10, 8) = 100; at(f, 8, 6) = 110; at(f, 8, 10) = 120;
        at(f, 8, 8) = 1000;
        // (0, 1): left and right both mirror to x = 2, up and down both to y = 3.
        at(f, 2, 1) = 10; at(f, 0, 3) = 20;
        at(f, 0, 1) = 999;
    }
    std::vector<HotPixel> hot(2);
    hot[0].x = 8; hot[0].y = 8;
    hot[1].x = 0; hot[1].y = 1;
    EXPECT_EQ(correctHotPixels(hot, w, h, frames, px.data()), 2);
    for (int f = 0; f < frames; ++f) {
        EXPECT_EQ(at(f, 8, 8), 105);
        EXPECT_EQ(at(f, 0, 1), 15);
        EXPECT_EQ(at(f, 6, 8), 90);   // neighbours untouched
    }
}
