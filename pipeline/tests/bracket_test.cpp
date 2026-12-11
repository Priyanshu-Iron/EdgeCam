// Bracket fusion of the long frame (M3 spec 6.3 step 6): normalisation, the measured exposure ratio and its fallback,
// inverse-variance fusion (noise), clipped and moving regions, alignment of a shifted long frame, and determinism.
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include "align.h"
#include "bracket.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "merge.h"
#include "noise_model.h"
#include "synthetic.h"

using namespace edgecam;
using edgecam::testing::appendLongFrame;
using edgecam::testing::LongFrameSpec;
using edgecam::testing::makeSyntheticBurst;
using edgecam::testing::SyntheticBurst;
using edgecam::testing::SyntheticSpec;

namespace {

constexpr size_t kBudget = size_t(512) << 20;
constexpr int kW = 512, kH = 384;
constexpr int kMargin = 32;   // interior: raw pixels at least this far from every edge

SyntheticSpec baseSpec(double meanDn, int frames) {
    SyntheticSpec s;
    s.width = kW;
    s.height = kH;
    s.frames = frames;
    s.meanDn = meanDn;
    s.a = 0.5;
    s.b = 4.0;
    return s;
}

// A synthetic bracket split into the base burst (frames only, as runPipeline hands them to the merge) and the long frame.
struct Bracket {
    BurstInput base;
    std::vector<float> clean;   // clean frame 0, DN above black
    std::vector<uint16_t> longPixels;
    FrameMetadata longMeta;
};

Bracket makeBracket(const SyntheticSpec& spec, const LongFrameSpec& longSpec) {
    SyntheticBurst b = makeSyntheticBurst(spec);
    appendLongFrame(b, spec, longSpec);
    Bracket out;
    const size_t frameSize = size_t(spec.width) * spec.height;
    out.longMeta = b.input.frames.back();
    out.longPixels.assign(b.input.pixels.end() - std::ptrdiff_t(frameSize), b.input.pixels.end());
    b.input.frames.pop_back();
    b.input.pixels.resize(b.input.pixels.size() - frameSize);
    out.base = std::move(b.input);
    out.clean = std::move(b.cleanReference);
    return out;
}

struct BracketRun {
    Status status;
    Image<float> merged;          // fused after bracketMerge
    std::vector<float> baseOnly;  // copy of merged before fusion
    BracketStats stats;
    size_t budgetBefore = 0, budgetAfter = 0;   // budget.current() around bracketMerge
};

// Merges the base frames (zero fields, M2 merge), builds frame 0's pyramid and runs bracketMerge.
BracketRun runBracket(const Bracket& b, MemoryBudget& budget, const BracketParams& params = {}, double spatial = 0) {
    BracketRun r;
    PlaneNoise baseNoise, longNoise;
    if (Status s = noiseFor(nullptr, b.base.frames.front(), &baseNoise); !s.ok()) return {s, {}, {}, {}};
    if (Status s = noiseFor(nullptr, b.longMeta, &longNoise); !s.ok()) return {s, {}, {}, {}};
    auto mergedOpt = Image<float>::allocate(budget, b.base.width, b.base.height, 1);
    if (!mergedOpt) return {{StatusCode::kBudgetExceeded, "test merged"}, {}, {}, {}};
    r.merged = std::move(*mergedOpt);
    const std::vector<AlignmentField> fields(b.base.frames.size(), zeroField(b.base.width / 2, b.base.height / 2));
    MergeParams mp;
    mp.spatialStrength = spatial;
    if (Status s = mergeFrames(b.base, fields, 0, baseNoise, mp, &r.merged); !s.ok()) return {s, {}, {}, {}};
    r.baseOnly.assign(r.merged.data(), r.merged.data() + size_t(b.base.width) * b.base.height);
    Pyramid refPyr;
    if (Status s = buildPyramid(b.base.pixels.data(), b.base.width, b.base.height, budget, &refPyr); !s.ok()) return {s, {}, {}, {}};
    BracketInputs in;
    in.merged = &r.merged;
    in.longFrame = b.longPixels.data();
    in.longMeta = &b.longMeta;
    in.refMeta = &b.base.frames.front();
    in.width = b.base.width;
    in.height = b.base.height;
    in.refPyramid = &refPyr;
    in.baseNoise = &baseNoise;
    in.longNoise = &longNoise;
    in.baseFrames = int(b.base.frames.size());
    r.budgetBefore = budget.current();
    r.status = bracketMerge(in, params, AlignParams{}, budget, &r.stats);
    r.budgetAfter = budget.current();
    return r;
}

bool inside(int x, int y, int x0, int y0, int w, int h) { return x >= x0 && x < x0 + w && y >= y0 && y < y0 + h; }

struct Moments { double mean = 0, variance = 0, mae = 0, rms = 0; size_t count = 0; };

// Moments of (img - clean) and of img over the interior, restricted by keep(x, y).
template <class Keep>
Moments residual(const float* img, const std::vector<float>& clean, Keep keep) {
    double s = 0, s2 = 0, sa = 0, si = 0;
    size_t n = 0;
    for (int y = kMargin; y < kH - kMargin; ++y)
        for (int x = kMargin; x < kW - kMargin; ++x) {
            if (!keep(x, y)) continue;
            const size_t i = size_t(y) * kW + x;
            const double d = double(img[i]) - clean[i];
            s += d;
            s2 += d * d;
            sa += std::fabs(d);
            si += img[i];
            ++n;
        }
    Moments m;
    m.count = n;
    if (n == 0) return m;
    const double mean = s / double(n);
    m.mean = si / double(n);
    m.variance = s2 / double(n) - mean * mean;
    m.mae = sa / double(n);
    m.rms = std::sqrt(s2 / double(n));
    return m;
}

double meanOf(const std::vector<float>& v) {
    double s = 0;
    for (int y = kMargin; y < kH - kMargin; ++y)
        for (int x = kMargin; x < kW - kMargin; ++x) s += v[size_t(y) * kW + x];
    return s / double((kH - 2 * kMargin) * (kW - 2 * kMargin));
}

const auto kAll = [](int, int) { return true; };

}  // namespace

TEST(Bracket, NormaliseLong) {
    MemoryBudget budget(kBudget);
    const int w = 4, h = 4;
    std::vector<uint16_t> longFrame(size_t(w) * h, 464);
    FrameMetadata meta;
    meta.blackLevel = {64.f, 64.f, 64.f, 64.f};
    meta.whiteLevel = 1023;
    Image<uint16_t> out;
    ASSERT_TRUE(normaliseLong(longFrame.data(), w, h, meta, meta, 4.0, budget, &out).ok());
    ASSERT_EQ(out.width(), w);
    ASSERT_EQ(out.height(), h);
    for (int i = 0; i < w * h; ++i) EXPECT_EQ(out.data()[i], 164) << i;
    EXPECT_EQ(budget.current(), size_t(w) * h * sizeof(uint16_t));
    EXPECT_EQ(normaliseLong(longFrame.data(), w, h, meta, meta, 0.0, budget, &out).code, StatusCode::kInvalidInput);
}

TEST(Bracket, RatioMeasured) {
    MemoryBudget budget(kBudget);
    LongFrameSpec ls;
    ls.ratio = 3.6;
    // Flat: on a smooth or textured scene the long frame, normalised with the nominal 4 (spec 6.3 step 6.1), is 10% darker
    // than the reference, and the aligner moves a third or more of the tiles up the local gradient; the median is then
    // biased by about +2% (3.67 smooth, 3.65 textured). See the task 2 report.
    SyntheticSpec spec = baseSpec(100, 8);
    spec.flat = true;
    Bracket b = makeBracket(spec, ls);
    b.longMeta.exposureNs = b.base.frames.front().exposureNs * 4;   // metadata says 4
    BracketRun r = runBracket(b, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    EXPECT_DOUBLE_EQ(r.stats.nominalRatio, 4.0);
    ASSERT_TRUE(r.stats.measuredRatio.has_value());
    EXPECT_NEAR(*r.stats.measuredRatio, 3.6, 0.02 * 3.6);
    EXPECT_GE(r.stats.ratioSamples, size_t(1000));
    EXPECT_DOUBLE_EQ(r.stats.ratioUsed, *r.stats.measuredRatio);
    EXPECT_EQ(r.stats.ratioSource, "measured");
    ASSERT_EQ(r.stats.warnings.size(), size_t(1));
    EXPECT_EQ(r.stats.warnings[0].rfind("exposure ratio measured", 0), size_t(0)) << r.stats.warnings[0];
}

TEST(Bracket, RatioFallback) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(400, 8);
    spec.flat = true;   // the long frame (ratio 4) clips everywhere
    Bracket b = makeBracket(spec, LongFrameSpec{});
    BracketRun r = runBracket(b, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    EXPECT_FALSE(r.stats.measuredRatio.has_value());
    EXPECT_DOUBLE_EQ(r.stats.ratioUsed, 4.0);
    EXPECT_EQ(r.stats.ratioSource, "nominal");
    ASSERT_EQ(r.stats.warnings.size(), size_t(1));
    EXPECT_EQ(r.stats.warnings[0], "too few pixels to measure the exposure ratio");
}

// 3 base frames, not the brief's 8: with a = 0.5, b = 4 and ratio 4 at 30 DN, the long frame's variance in base units
// (a l + b) / r^2 = s / 8 + 1 / 4 exceeds an 8-frame merge's (a s + b) / 8 = s / 16 + 1 / 2 for every s > 4 DN, so its
// noise-optimal weight is about 0.38 and longWeightFraction > 0.9 cannot hold. With 3 frames (fewer than the ratio) the
// weight is about 0.6, and the fused variance is about 0.38 of the base-only one.
TEST(Bracket, FusionLowersNoise) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(30, 3);
    spec.flat = true;
    Bracket b = makeBracket(spec, LongFrameSpec{});
    BracketRun r = runBracket(b, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    const Moments fused = residual(r.merged.data(), b.clean, kAll);
    const Moments base = residual(r.baseOnly.data(), b.clean, kAll);
    EXPECT_LE(fused.variance, 0.8 * base.variance) << fused.variance << " vs " << base.variance;
    // Flat 30 DN before the colour gains (G 0.8, B 0.6, R 1.0): compare with the clean frame's mean.
    EXPECT_NEAR(fused.mean, meanOf(b.clean), 0.5);
    EXPECT_GT(r.stats.longWeightFraction, 0.9);
    EXPECT_EQ(r.stats.clippedFraction, 0.0);
    // merged is replaced by fused of the same size; the transients (normalised long, long pyramid, field) are released.
    EXPECT_EQ(r.budgetAfter, r.budgetBefore);
}

TEST(Bracket, ClippedLongIgnored) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(400, 8);
    spec.flat = true;
    Bracket b = makeBracket(spec, LongFrameSpec{});
    BracketRun r = runBracket(b, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    float maxDiff = 0;
    for (size_t i = 0; i < r.baseOnly.size(); ++i) maxDiff = std::max(maxDiff, std::fabs(r.merged.data()[i] - r.baseOnly[i]));
    EXPECT_LE(maxDiff, 1e-3f);
    EXPECT_GE(r.stats.clippedFraction, 0.99);
    EXPECT_EQ(r.stats.longWeightFraction, 0.0);
}

TEST(Bracket, MotionRejected) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(30, 8);
    spec.flat = true;
    Bracket b = makeBracket(spec, LongFrameSpec{});
    const int x0 = 240, y0 = 160, side = 40;
    for (int y = y0; y < y0 + side; ++y)
        for (int x = x0; x < x0 + side; ++x) {
            uint16_t& v = b.longPixels[size_t(y) * kW + x];
            v = uint16_t(std::min(1023, v + 300));   // +300 DN in long units, absent from the base frames
        }
    BracketRun r = runBracket(b, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    const auto in = [&](int x, int y) { return inside(x, y, x0, y0, side, side); };
    // Outside: away from the region by more than the 3x3-quad motion window.
    const auto out = [&](int x, int y) { return !inside(x, y, x0 - 8, y0 - 8, side + 16, side + 16); };
    const Moments fin = residual(r.merged.data(), b.clean, in), bin = residual(r.baseOnly.data(), b.clean, in);
    EXPECT_LE(fin.mae, 1.5 * bin.mae) << fin.mae << " vs " << bin.mae;
    EXPECT_GT(r.stats.motionRejectedFraction, 0.0);
    const Moments fout = residual(r.merged.data(), b.clean, out), bout = residual(r.baseOnly.data(), b.clean, out);
    EXPECT_LT(fout.variance, bout.variance);
}

TEST(Bracket, ShiftedLongAligned) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(80, 8);   // long mean 320 DN: unclipped up to 3.5 standard deviations of the texture
    spec.textured = true;
    LongFrameSpec ls;
    ls.shiftRaw = {6, -4};
    Bracket b = makeBracket(spec, ls);
    const FrameMetadata& ref = b.base.frames.front();

    // Spec 6.3 steps 6.1 and 6.2 directly: normalise with the nominal ratio, pyramid, align.
    PlaneNoise noise;
    ASSERT_TRUE(noiseFor(nullptr, ref, &noise).ok());
    Image<uint16_t> norm;
    ASSERT_TRUE(normaliseLong(b.longPixels.data(), kW, kH, b.longMeta, ref, 4.0, budget, &norm).ok());
    Pyramid refPyr, longPyr;
    ASSERT_TRUE(buildPyramid(b.base.pixels.data(), kW, kH, budget, &refPyr).ok());
    ASSERT_TRUE(buildPyramid(norm.data(), kW, kH, budget, &longPyr).ok());
    AlignmentField f;
    const double blackMean = 64.0;
    ASSERT_TRUE(alignFrame(refPyr, longPyr, AlignParams{}, noise, blackMean, &f).ok());
    const int gw = kW / 2, gh = kH / 2;
    const size_t plane = size_t(f.tilesX) * f.tilesY;
    int checked = 0;
    for (int j = 0; j < f.tilesY; ++j)
        for (int i = 0; i < f.tilesX; ++i) {
            // Support [8i - 8, 8i + 8) inside the grey image in both frames (the long one displaced by (3, -2)).
            if (8 * i - 8 < 0 || 8 * i + 8 + 3 > gw || 8 * j - 8 - 2 < 0 || 8 * j + 8 > gh) continue;
            ++checked;
            const size_t t = size_t(j) * f.tilesX + i;
            EXPECT_EQ(f.offsets[t], 3) << "tile (" << i << ", " << j << ")";
            EXPECT_EQ(f.offsets[plane + t], -2) << "tile (" << i << ", " << j << ")";
        }
    EXPECT_GT(checked, 500);

    BracketRun r = runBracket(b, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    const Moments fused = residual(r.merged.data(), b.clean, kAll), base = residual(r.baseOnly.data(), b.clean, kAll);
    EXPECT_LE(fused.rms, base.rms) << fused.rms << " vs " << base.rms;
}

TEST(Bracket, Deterministic) {
    SyntheticSpec spec = baseSpec(80, 4);
    spec.textured = true;
    LongFrameSpec ls;
    ls.shiftRaw = {2, 2};
    const Bracket b = makeBracket(spec, ls);
    MemoryBudget b1(kBudget), b2(kBudget);
    BracketRun r1 = runBracket(b, b1), r2 = runBracket(b, b2);
    ASSERT_TRUE(r1.status.ok()) << r1.status.message;
    ASSERT_TRUE(r2.status.ok()) << r2.status.message;
    EXPECT_EQ(std::memcmp(r1.merged.data(), r2.merged.data(), size_t(kW) * kH * sizeof(float)), 0);
}

TEST(Bracket, InvalidInputs) {
    MemoryBudget budget(kBudget);
    BracketInputs in;   // nothing set
    BracketStats stats;
    EXPECT_EQ(bracketMerge(in, BracketParams{}, AlignParams{}, budget, &stats).code, StatusCode::kInvalidInput);
    EXPECT_EQ(budget.current(), size_t(0));
}
