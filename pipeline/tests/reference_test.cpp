// Reference frame choice (spec section 6.3): sharpness over the central half of the grey image, sharpest wins,
// ties go to the earliest frame.
#include <gtest/gtest.h>

#include <algorithm>
#include <cstdint>
#include <vector>

#include "align.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "reference.h"
#include "synthetic.h"

using namespace edgecam;

namespace {

// 5x5 box blur over same-colour samples (raw step 2), edges clamped to the same CFA phase.
std::vector<uint16_t> blurBayer(const std::vector<uint16_t>& in, int w, int h) {
    std::vector<uint16_t> out(in.size());
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            uint32_t s = 0;
            for (int j = -2; j <= 2; ++j) {
                int yy = y + 2 * j;
                while (yy < 0) yy += 2;
                while (yy >= h) yy -= 2;
                for (int i = -2; i <= 2; ++i) {
                    int xx = x + 2 * i;
                    while (xx < 0) xx += 2;
                    while (xx >= w) xx -= 2;
                    s += in[size_t(yy) * w + xx];
                }
            }
            out[size_t(y) * w + x] = uint16_t((s + 12) / 25);
        }
    }
    return out;
}

double greySharpness(const std::vector<uint16_t>& bayer, int w, int h) {
    MemoryBudget budget(size_t(16) << 20);
    Pyramid p;
    const Status s = buildPyramid(bayer.data(), w, h, budget, &p);
    EXPECT_TRUE(s.ok()) << s.message;
    return sharpness(p.levels[0]);
}

}  // namespace

TEST(Reference, SharpnessOfFlatAndRampImages) {
    MemoryBudget budget(1 << 20);
    auto flat = Image<uint16_t>::allocate(budget, 40, 20);
    ASSERT_TRUE(flat.has_value());
    std::fill(flat->data(), flat->data() + 40 * 20, uint16_t(300));
    EXPECT_EQ(sharpness(*flat), 0.0);
    // g(u, v) = 3u + 2v: every gradient term is 3^2 + 2^2 = 13.
    auto ramp = Image<uint16_t>::allocate(budget, 40, 20);
    ASSERT_TRUE(ramp.has_value());
    for (int v = 0; v < 20; ++v)
        for (int u = 0; u < 40; ++u) ramp->data()[v * 40 + u] = uint16_t(3 * u + 2 * v);
    EXPECT_DOUBLE_EQ(sharpness(*ramp), 13.0);
    // Only the central half counts: a spike in the outer border changes nothing.
    ramp->data()[1 * 40 + 1] = 60000;
    EXPECT_DOUBLE_EQ(sharpness(*ramp), 13.0);
}

TEST(Reference, ReferenceIsSharpest) {
    edgecam::testing::SyntheticSpec spec;
    spec.frames = 1;
    spec.noise = false;
    const edgecam::testing::SyntheticBurst burst = edgecam::testing::makeSyntheticBurst(spec);
    const int w = burst.input.width, h = burst.input.height;
    const std::vector<uint16_t> sharp(burst.input.pixels.begin(), burst.input.pixels.begin() + size_t(w) * h);
    const std::vector<uint16_t> blurred = blurBayer(sharp, w, h);

    const double sSharp = greySharpness(sharp, w, h);
    const double sBlur = greySharpness(blurred, w, h);
    EXPECT_GT(sSharp, sBlur);
    EXPECT_EQ(chooseReference({sBlur, sSharp, sBlur}), 1);
    EXPECT_EQ(chooseReference({sSharp, sSharp, sSharp}), 0);
}

TEST(Reference, ChooseReferenceTiesAndSingleFrame) {
    EXPECT_EQ(chooseReference({5.0}), 0);
    EXPECT_EQ(chooseReference({1.0, 3.0, 3.0}), 1);
    EXPECT_EQ(chooseReference({2.0, 1.0}), 0);
}
