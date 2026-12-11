// Hierarchical tile alignment (spec section 6.4): offsets recovered on synthetic bursts with exact shifts, two
// regions moving differently, noise, the residual ratio of a static pair, determinism, and the generator's
// search order and ties.
#include <HalideBuffer.h>
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cstdint>
#include <optional>
#include <vector>

#include "align.h"
#include "edgecam/pipeline.h"
#include "hl_align_l1.h"
#include "hl_align_l2.h"
#include "memory.h"
#include "noise_model.h"
#include "synthetic.h"

using namespace edgecam;
using edgecam::testing::makeSyntheticBurst;
using edgecam::testing::SyntheticBurst;
using edgecam::testing::SyntheticSpec;

namespace {

constexpr size_t kBudget = size_t(512) << 20;
constexpr int kSplitRaw = 272;   // OppositeLargeShifts: raw column where the two motions meet (off every coarse grid)

Pyramid pyramidOf(const BurstInput& in, int frame, MemoryBudget& budget) {
    Pyramid p;
    const uint16_t* f = in.pixels.data() + size_t(in.width) * in.height * size_t(frame);
    EXPECT_TRUE(buildPyramid(f, in.width, in.height, budget, &p).ok());
    return p;
}

constexpr double kBlack = 64.0;   // synthetic black level

// The synthetic bursts' noise model (a s + b with SyntheticSpec's defaults), uncorrelated.
PlaneNoise specNoise(double a = 0.5, double b = 4.0) {
    PlaneNoise n;
    n.a = {a, a, a, a};
    n.b = {b, b, b, b};
    n.correlationFactor = 1;
    return n;
}

AlignmentField alignPair(const BurstInput& in, int refFrame, int altFrame) {
    MemoryBudget budget(kBudget);
    Pyramid ref = pyramidOf(in, refFrame, budget);
    Pyramid alt = pyramidOf(in, altFrame, budget);
    AlignmentField f;
    const Status s = alignFrame(ref, alt, AlignParams{}, specNoise(), kBlack, &f);
    EXPECT_TRUE(s.ok()) << s.message;
    return f;
}

std::array<int, 2> offsetAt(const AlignmentField& f, int i, int j) {
    const size_t t = size_t(j) * f.tilesX + i, plane = size_t(f.tilesX) * f.tilesY;
    return {f.offsets[t], f.offsets[plane + t]};
}

// The L0 tile (i, j) covers [8i - 8, 8i + 8) x [8j - 8, 8j + 8); true when that support, and the support moved by
// every offset in `offsets`, lies inside [x0, x1) x [y0, y1) (grey pixels).
bool supportInside(int i, int j, const std::vector<std::array<int, 2>>& offsets, int x0, int x1, int y0, int y1) {
    std::vector<std::array<int, 2>> all = offsets;
    all.push_back({0, 0});
    for (const auto& o : all) {
        if (8 * i - 8 + o[0] < x0 || 8 * i + 8 + o[0] > x1) return false;
        if (8 * j - 8 + o[1] < y0 || 8 * j + 8 + o[1] > y1) return false;
    }
    return true;
}

SyntheticSpec pairSpec(int width, int height, std::array<int, 2> shiftRaw, bool noise) {
    SyntheticSpec s;
    s.width = width;
    s.height = height;
    s.frames = 2;
    s.shiftsRaw = {{0, 0}, shiftRaw};
    s.noise = noise;
    // The default smooth scene (at most 12 cycles across the frame) has too little detail for these tests: its L3 at
    // 1024x768 is 16x12 pixels of aliasing, and at 512x384 its L0 gradient (about 2.7 DN per grey pixel) is below the
    // grey noise (about 5 DN), so even an exhaustive L1 search leaves 16% of static tiles off zero.
    s.textured = true;
    return s;
}

// Checks every tile whose support lies inside the image in both frames; returns {exact, checked}.
std::array<int, 2> countExact(const AlignmentField& f, int greyW, int greyH, std::array<int, 2> expected) {
    int exact = 0, checked = 0;
    for (int j = 0; j < f.tilesY; ++j) {
        for (int i = 0; i < f.tilesX; ++i) {
            if (!supportInside(i, j, {expected}, 0, greyW, 0, greyH)) continue;
            ++checked;
            if (offsetAt(f, i, j) == expected) ++exact;
        }
    }
    return {exact, checked};
}

}  // namespace

TEST(Align, GlobalShiftRecovered) {
    const SyntheticBurst b = makeSyntheticBurst(pairSpec(512, 384, {-6, 4}, false));
    const AlignmentField f = alignPair(b.input, 0, 1);
    ASSERT_EQ(f.tilesX, 256 / 8 + 1);
    ASSERT_EQ(f.tilesY, 192 / 8 + 1);
    ASSERT_EQ(f.offsets.size(), size_t(f.tilesX) * f.tilesY * 2);
    ASSERT_EQ(f.distance.size(), size_t(f.tilesX) * f.tilesY);
    for (int j = 0; j < f.tilesY; ++j) {
        for (int i = 0; i < f.tilesX; ++i) {
            if (!supportInside(i, j, {{-3, 2}}, 0, 256, 0, 192)) continue;
            const auto o = offsetAt(f, i, j);
            EXPECT_EQ(o[0], -3) << "tile (" << i << ", " << j << ")";
            EXPECT_EQ(o[1], 2) << "tile (" << i << ", " << j << ")";
            EXPECT_EQ(f.distance[size_t(j) * f.tilesX + i], 0.f) << "tile (" << i << ", " << j << ")";
        }
    }
}

TEST(Align, LargeShiftRecovered) {
    const SyntheticBurst b = makeSyntheticBurst(pairSpec(1024, 768, {120, -80}, false));
    const AlignmentField f = alignPair(b.input, 0, 1);
    const auto [exact, checked] = countExact(f, 512, 384, {60, -40});
    ASSERT_GT(checked, 100);
    EXPECT_EQ(exact, checked);
}

TEST(Align, TwoRegions) {
    // Frame 1 of each burst: content shifted by (4, 0) raw in A, (-4, 2) raw in B; frame 0 is the same scene.
    const SyntheticBurst a = makeSyntheticBurst(pairSpec(512, 384, {4, 0}, false));
    SyntheticBurst c = makeSyntheticBurst(pairSpec(512, 384, {-4, 2}, false));
    ASSERT_EQ(a.input.pixels.size(), c.input.pixels.size());
    const size_t frame = size_t(512) * 384;
    for (size_t k = 0; k < frame; ++k) ASSERT_EQ(a.input.pixels[k], c.input.pixels[k]);
    // Composite frame 1: left half (raw x < 256) from A, right half from B.
    for (int y = 0; y < 384; ++y)
        for (int x = 0; x < 256; ++x) c.input.pixels[frame + size_t(y) * 512 + x] = a.input.pixels[frame + size_t(y) * 512 + x];
    const AlignmentField f = alignPair(c.input, 0, 1);
    int left = 0, right = 0;
    for (int j = 0; j < f.tilesY; ++j) {
        for (int i = 0; i < f.tilesX; ++i) {
            const auto o = offsetAt(f, i, j);
            if (supportInside(i, j, {{2, 0}, {-2, 1}}, 0, 128, 0, 192)) {
                ++left;
                EXPECT_EQ(o, (std::array<int, 2>{2, 0})) << "left tile (" << i << ", " << j << ")";
            } else if (supportInside(i, j, {{2, 0}, {-2, 1}}, 128, 256, 0, 192)) {
                ++right;
                EXPECT_EQ(o, (std::array<int, 2>{-2, 1})) << "right tile (" << i << ", " << j << ")";
            }
        }
    }
    EXPECT_GT(left, 100);
    EXPECT_GT(right, 100);
}

TEST(Align, NoiseRobust) {
    SyntheticSpec s = pairSpec(512, 384, {-6, 4}, true);
    s.a = 0.5;
    s.b = 4;
    s.meanDn = 200;
    const SyntheticBurst b = makeSyntheticBurst(s);
    const AlignmentField f = alignPair(b.input, 0, 1);
    const auto [exact, checked] = countExact(f, 256, 192, {-3, 2});
    ASSERT_GT(checked, 400);
    EXPECT_GE(double(exact), 0.99 * checked) << exact << " of " << checked << " tiles exact";
}

TEST(Align, ZeroShiftResidualNearOne) {
    SyntheticSpec s = pairSpec(512, 384, {0, 0}, true);
    const SyntheticBurst b = makeSyntheticBurst(s);
    MemoryBudget budget(kBudget);
    Pyramid ref = pyramidOf(b.input, 0, budget);
    Pyramid alt = pyramidOf(b.input, 1, budget);
    AlignmentField f;
    const PlaneNoise noise = specNoise(s.a, s.b);
    ASSERT_TRUE(alignFrame(ref, alt, AlignParams{}, noise, kBlack, &f).ok());
    const ResidualStats r = residualStats(f, ref.levels[0], noise, kBlack);
    EXPECT_GE(r.median, 0.8);
    EXPECT_LE(r.median, 1.3);
    EXPECT_GE(r.p90, r.median);
    EXPECT_LT(r.meanOffsetPx, 0.05);
}

// Spec 6.4 zero-bias and spec 11 ("nothing better than zero -> zero offsets"): a static pair whose only difference is
// noise, on the default smooth scene (too little detail for the search to lock on: without the bias about 16 % of its
// tiles wander off zero, chasing the noise), keeps offset 0 on at least 99 % of the tiles.
TEST(Align, StaticNoiseOnlyStaysAtZero) {
    for (uint32_t seed : {1u, 2u, 3u}) {
        SyntheticSpec s;
        s.width = 512;
        s.height = 384;
        s.frames = 2;
        s.noise = true;   // default smooth scene, no shift
        s.seed = seed;
        const SyntheticBurst b = makeSyntheticBurst(s);
        MemoryBudget budget(kBudget);
        Pyramid ref = pyramidOf(b.input, 0, budget);
        Pyramid alt = pyramidOf(b.input, 1, budget);
        AlignmentField f;
        const PlaneNoise noise = specNoise(s.a, s.b);
        ASSERT_TRUE(alignFrame(ref, alt, AlignParams{}, noise, kBlack, &f).ok());
        const size_t plane = size_t(f.tilesX) * f.tilesY;
        size_t zero = 0;
        for (size_t t = 0; t < plane; ++t) zero += f.offsets[t] == 0 && f.offsets[plane + t] == 0;
        EXPECT_GE(double(zero), 0.99 * double(plane)) << "seed " << seed << ": " << zero << " of " << plane << " tiles at zero";
        const ResidualStats r = residualStats(f, ref.levels[0], noise, kBlack);
        EXPECT_LT(r.meanOffsetPx, 0.5) << "seed " << seed;
        // Distances are those of the offsets kept: at zero, the plain noise residual, near 1 of the prediction.
        EXPECT_GE(r.median, 0.9) << "seed " << seed;
        EXPECT_LE(r.median, 1.2) << "seed " << seed;
    }
}

TEST(Align, Deterministic) {
    const SyntheticBurst b = makeSyntheticBurst(pairSpec(512, 384, {-6, 4}, true));
    const AlignmentField f1 = alignPair(b.input, 0, 1);
    const AlignmentField f2 = alignPair(b.input, 0, 1);
    EXPECT_EQ(f1.tilesX, f2.tilesX);
    EXPECT_EQ(f1.tilesY, f2.tilesY);
    EXPECT_EQ(f1.offsets, f2.offsets);
    EXPECT_EQ(f1.distance, f2.distance);
}

TEST(Align, ZeroFieldIsTheMergeGrid) {
    const AlignmentField f = zeroField(2048, 1536);
    EXPECT_EQ(f.tilesX, 257);
    EXPECT_EQ(f.tilesY, 193);
    EXPECT_EQ(f.offsets, std::vector<int16_t>(size_t(257) * 193 * 2, 0));
    EXPECT_EQ(f.distance, std::vector<float>(size_t(257) * 193, 0.f));
}

TEST(Align, ResidualStatsOffsets) {
    // Offsets (3, 4) on one tile and 0 elsewhere: mean and max of |offset| in grey pixels.
    AlignmentField f = zeroField(16, 16);   // 3 x 3 tiles
    const size_t plane = size_t(f.tilesX) * f.tilesY;
    f.offsets[4] = 3;
    f.offsets[plane + 4] = 4;
    MemoryBudget budget(1 << 20);
    std::optional<Image<uint16_t>> grey = Image<uint16_t>::allocate(budget, 16, 16);
    ASSERT_TRUE(grey.has_value());
    PlaneNoise noise;
    noise.b = {4, 4, 4, 4};
    const ResidualStats r = residualStats(f, *grey, noise, 0.0);
    EXPECT_DOUBLE_EQ(r.maxOffsetPx, 5.0);
    EXPECT_DOUBLE_EQ(r.meanOffsetPx, 5.0 / 9);
    EXPECT_DOUBLE_EQ(r.median, 0.0);   // distances are all 0
}

TEST(Align, RejectsBadRadiusOrPyramid) {
    const SyntheticBurst b = makeSyntheticBurst(pairSpec(256, 192, {0, 0}, false));
    MemoryBudget budget(kBudget);
    Pyramid ref = pyramidOf(b.input, 0, budget);
    Pyramid alt = pyramidOf(b.input, 1, budget);
    AlignmentField f;
    AlignParams p;
    p.searchRadiusCoarse = 5;
    const PlaneNoise noise = specNoise();
    EXPECT_EQ(alignFrame(ref, alt, p, noise, kBlack, &f).code, StatusCode::kInvalidInput);
    p = AlignParams{};
    p.searchRadiusFine = -1;
    EXPECT_EQ(alignFrame(ref, alt, p, noise, kBlack, &f).code, StatusCode::kInvalidInput);
    Pyramid empty;
    EXPECT_EQ(alignFrame(ref, empty, AlignParams{}, noise, kBlack, &f).code, StatusCode::kInvalidInput);
    EXPECT_EQ(alignFrame(ref, alt, AlignParams{}, noise, kBlack, nullptr).code, StatusCode::kInvalidInput);
}

// Generator search order: lowest distance, then smallest |dx| + |dy|, then smallest dy, then smallest dx.
TEST(AlignGenerator, TiesPreferTheStartThenSmallestStep) {
    // Constant images: every displacement has distance 0, so the start (init) wins.
    Halide::Runtime::Buffer<uint16_t, 2> ref(40, 40), alt(40, 40);
    ref.fill(100);
    alt.fill(100);
    Halide::Runtime::Buffer<int16_t, 3> init(2, 2, 2), offs(2, 2, 2);
    init.fill(0);
    init(1, 1, 0) = 3;
    init(1, 1, 1) = -2;
    Halide::Runtime::Buffer<float, 2> dist(2, 2);
    Halide::Runtime::Buffer<uint64_t, 2> sum(2, 2);
    ASSERT_EQ(hl_align_l2(ref, alt, init, 4, 8, 0, offs, dist, sum), 0);
    EXPECT_EQ(offs(0, 0, 0), 0);
    EXPECT_EQ(offs(0, 0, 1), 0);
    EXPECT_EQ(offs(1, 1, 0), 3);
    EXPECT_EQ(offs(1, 1, 1), -2);

    // Ref is a vertical step (x < 20 -> 0, else 1000); alt equals ref, so the column offset is forced to 0 but
    // every dy ties (vertically constant). Ties then go to |dx| + |dy| = 0. With the start at dy = -3 off the step,
    // dy = 0 relative to the start is kept.
    for (int y = 0; y < 40; ++y)
        for (int x = 0; x < 40; ++x) ref(x, y) = alt(x, y) = x < 20 ? 0 : 1000;
    init.fill(0);
    init(0, 0, 1) = -3;
    ASSERT_EQ(hl_align_l1(ref, alt, init, 2, 8, 8, offs, dist, sum), 0);
    EXPECT_EQ(offs(0, 0, 0), 0);
    EXPECT_EQ(offs(0, 0, 1), -3);
    EXPECT_EQ(dist(0, 0), 0.f);

    // Two equal minima at the same |dx| + |dy|: alt = ref shifted so that dx = -1 and dx = +1 both match exactly
    // (a period-2 pattern in x); the smaller dx wins after dy.
    for (int y = 0; y < 40; ++y)
        for (int x = 0; x < 40; ++x) {
            ref(x, y) = (x % 2) ? 500 : 0;
            alt(x, y) = (x % 2) ? 0 : 500;
        }
    init.fill(0);
    ASSERT_EQ(hl_align_l2(ref, alt, init, 1, 8, 0, offs, dist, sum), 0);
    // Tile (1, 1) covers [8, 16)^2, so its search never reaches the clamped edge.
    EXPECT_EQ(offs(1, 1, 0), -1);
    EXPECT_EQ(offs(1, 1, 1), 0);
    EXPECT_EQ(dist(1, 1), 0.f);

    // dy decides before dx: a diagonal period-2 pattern (alt is ref with the phase of x + y flipped) matches exactly at
    // (-1, 0), (1, 0), (0, -1) and (0, 1), all with |dx| + |dy| = 1. The smallest dx alone would pick (-1, 0); the
    // smallest dy picks (0, -1).
    for (int y = 0; y < 40; ++y)
        for (int x = 0; x < 40; ++x) {
            ref(x, y) = ((x + y) % 2) ? 500 : 0;
            alt(x, y) = ((x + y) % 2) ? 0 : 500;
        }
    init.fill(0);
    ASSERT_EQ(hl_align_l2(ref, alt, init, 1, 8, 0, offs, dist, sum), 0);
    EXPECT_EQ(offs(1, 1, 0), 0);
    EXPECT_EQ(offs(1, 1, 1), -1);
    EXPECT_EQ(sum(1, 1), 0u);
}

TEST(AlignGenerator, DistanceIsMeanPerPixel) {
    // alt = ref + 3 everywhere: mean absolute difference 3 (L1), mean squared difference 9 (L2) at offset 0.
    Halide::Runtime::Buffer<uint16_t, 2> ref(32, 32), alt(32, 32);
    for (int y = 0; y < 32; ++y)
        for (int x = 0; x < 32; ++x) {
            ref(x, y) = uint16_t(100 + ((x * 37 + y * 91) % 200) * 10);
            alt(x, y) = uint16_t(ref(x, y) + 3);
        }
    Halide::Runtime::Buffer<int16_t, 3> init(2, 2, 2), offs(2, 2, 2);
    init.fill(0);
    Halide::Runtime::Buffer<float, 2> dist(2, 2);
    Halide::Runtime::Buffer<uint64_t, 2> sum(2, 2);
    ASSERT_EQ(hl_align_l2(ref, alt, init, 0, 8, 0, offs, dist, sum), 0);
    EXPECT_FLOAT_EQ(dist(1, 1), 9.f);
    EXPECT_EQ(sum(1, 1), 64u * 9u);   // exact integer sum
    ASSERT_EQ(hl_align_l1(ref, alt, init, 0, 8, -8, offs, dist, sum), 0);
    EXPECT_FLOAT_EQ(dist(1, 1), 3.f);
    EXPECT_EQ(sum(1, 1), 256u * 3u);
}

// Candidate tiles (spec 6.4): the coarser tile holding the fine tile's centre and the neighbour on the centre's side.
TEST(AlignCandidates, HolderAndNeighbourOnTheCentreSide) {
    auto pick = [](int c, int factor, int n) {
        std::array<int, 2> r{};
        detail::coarseTiles(c, factor, n, &r[0], &r[1]);
        return r;
    };
    // L1 -> L0 (factor 2): a coarser tile spans 16 fine pixels, its middle at 8.
    EXPECT_EQ(pick(20, 2, 10), (std::array<int, 2>{1, 0}));    // 20 = 16 + 4: lower half of tile 1, neighbour 0
    EXPECT_EQ(pick(28, 2, 10), (std::array<int, 2>{1, 2}));    // upper half of tile 1, neighbour 2
    EXPECT_EQ(pick(24, 2, 10), (std::array<int, 2>{1, 2}));    // exactly the middle: + side
    EXPECT_EQ(pick(16, 2, 10), (std::array<int, 2>{1, 0}));    // tile start: lower half
    // L2 -> L1 (factor 4): span 32, middle at 16.
    EXPECT_EQ(pick(36, 4, 10), (std::array<int, 2>{1, 0}));
    EXPECT_EQ(pick(60, 4, 10), (std::array<int, 2>{1, 2}));
    // Clamping at both ends of the coarser grid.
    EXPECT_EQ(pick(4, 4, 10), (std::array<int, 2>{0, 0}));     // lower half of tile 0: neighbour -1 clamps to 0
    EXPECT_EQ(pick(316, 4, 10), (std::array<int, 2>{9, 9}));   // upper half of the last tile: 10 clamps to 9
    EXPECT_EQ(pick(1000, 4, 10), (std::array<int, 2>{9, 9}));  // beyond the grid
    EXPECT_EQ(pick(-4, 2, 10), (std::array<int, 2>{0, 0}));    // before the grid (L0 tiles start at -8)
}

// Opposite large shifts: content left of raw column 272 moved +32 raw in x (grey +16), right of it -32 (grey -16).
// From 0, L1 and L0 reach only 4 x 2 + 2 = 10 grey, so every tile depends on the coarse levels. The split (grey 136,
// L1 68, L2 17) lies inside coarse tiles, which then see both motions; fine tiles beside the split are recovered only
// through the neighbour candidate on their own side. At 512x384 L3 is a single tile, which is why the shift is 32
// raw: at 40 raw the right half is beyond reach of any candidate (L2 radius 4 around one L3 offset).
TEST(Align, OppositeLargeShiftsUseNeighbourCandidates) {
    const SyntheticBurst a = makeSyntheticBurst(pairSpec(512, 384, {32, 0}, false));
    SyntheticBurst c = makeSyntheticBurst(pairSpec(512, 384, {-32, 0}, false));
    const size_t frame = size_t(512) * 384;
    for (int y = 0; y < 384; ++y)
        for (int x = 0; x < kSplitRaw; ++x) c.input.pixels[frame + size_t(y) * 512 + x] = a.input.pixels[frame + size_t(y) * 512 + x];
    const AlignmentField f = alignPair(c.input, 0, 1);
    const int split = kSplitRaw / 2;   // grey
    int left = 0, right = 0, nearLeft = 0, nearRight = 0;
    for (int j = 0; j < f.tilesY; ++j) {
        for (int i = 0; i < f.tilesX; ++i) {
            const auto o = offsetAt(f, i, j);
            if (supportInside(i, j, {{16, 0}}, 0, split, 0, 192)) {
                ++left;
                if (8 * i + 8 + 16 > split - 32) ++nearLeft;
                EXPECT_EQ(o, (std::array<int, 2>{16, 0})) << "left tile (" << i << ", " << j << ")";
            } else if (supportInside(i, j, {{-16, 0}}, split, 256, 0, 192)) {
                ++right;
                if (8 * i - 8 - 16 < split + 32) ++nearRight;
                EXPECT_EQ(o, (std::array<int, 2>{-16, 0})) << "right tile (" << i << ", " << j << ")";
            }
        }
    }
    EXPECT_GT(left, 100);
    EXPECT_GT(right, 100);
    EXPECT_GT(nearLeft, 40);   // alt support within 32 grey (one L2 tile is 64) of the split
    EXPECT_GT(nearRight, 40);
}
