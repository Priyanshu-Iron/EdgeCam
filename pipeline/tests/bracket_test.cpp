// Bracket fusion of the long frame (M3 spec 6.3 step 6): normalisation, the measured exposure ratio and its fallback,
// inverse-variance fusion (noise), clipped and moving regions, alignment of a shifted long frame, and determinism.
#include <HalideBuffer.h>
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "align.h"
#include "bracket.h"
#include "edgecam/pipeline.h"
#include "hl_bracket_fuse.h"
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
    const std::vector<float> ones(b.base.frames.size(), 1.0f);   // weights 1: the M2 merge
    if (Status s = mergeFrames(b.base, fields, 0, baseNoise, mp, ones, &r.merged); !s.ok()) return {s, {}, {}, {}};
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
    if (r.status.ok()) EXPECT_EQ(refPyr.levels[0].width(), 0) << "reference pyramid not released";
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

// Noise-optimal long weight of spec 6.3 at clean base signal s (a = 0.5, b = 4): v_m / (v_l + v_m).
double expectedWeight(double s, double ratio, int baseFrames) {
    const double vl = (0.5 * ratio * s + 4.0) / (ratio * ratio), vm = (0.5 * s + 4.0) / baseFrames;
    return vm / (vl + vm);
}

// Share of pixels whose expected weight is above 0.5 on a flat scene of meanDn (GBRG: G 0.8, B 0.6, R 1.0, G 0.8).
double expectedHeavyFraction(double meanDn, double ratio, int baseFrames, double* minW, double* maxW) {
    const double gains[4] = {0.8, 0.6, 1.0, 0.8};
    double heavy = 0;
    *minW = 1;
    *maxW = 0;
    for (double g : gains) {
        const double w = expectedWeight(meanDn * g, ratio, baseFrames);
        *minW = std::min(*minW, w);
        *maxW = std::max(*maxW, w);
        heavy += w > 0.5 ? 0.25 : 0;
    }
    return heavy;
}

// hl_bracket_fuse called directly with zero offsets (black 64, a = 0.5, b = 4 for both, ratio 4, 8 base frames,
// clip level 0.9 x 1023 raw DN, motionSigma 3): the clip rule without the aligner.
struct Direct {
    std::vector<float> fused;
    std::array<long long, 3> counts{};   // pixels with w > 0.5, clipped quads, unclipped quads with c < 1
    int err = 0;
};

Direct fuseDirect(const std::vector<float>& merged, const std::vector<uint16_t>& raw, int w, int h) {
    Halide::Runtime::Buffer<float> m(const_cast<float*>(merged.data()), w, h);
    Halide::Runtime::Buffer<uint16_t> l(const_cast<uint16_t*>(raw.data()), w, h);
    Halide::Runtime::Buffer<int16_t> off(w / 16 + 1, h / 16 + 1, 2);
    off.fill(0);
    Halide::Runtime::Buffer<float> black(4), noise(8);
    black.fill(64.f);
    for (int p = 0; p < 4; ++p) {
        noise(p) = 0.5f;
        noise(4 + p) = 4.f;
    }
    Direct d;
    d.fused.assign(size_t(w) * h, 0.f);
    Halide::Runtime::Buffer<float> fused(d.fused.data(), w, h);
    Halide::Runtime::Buffer<int32_t> stats(3, h / 2);
    d.err = hl_bracket_fuse(m, l, off, black, noise, noise, 4.f, 8, float(0.9 * 1023), 3.f, fused, stats);
    for (int v = 0; v < h / 2; ++v)
        for (int k = 0; k < 3; ++k) d.counts[size_t(k)] += stats(k, v);
    return d;
}

}  // namespace

TEST(Bracket, NormaliseLong) {
    MemoryBudget budget(kBudget);
    const int w = 4, h = 4;
    std::vector<uint16_t> longFrame(size_t(w) * h, 460);
    FrameMetadata longMeta, refMeta;
    longMeta.blackLevel = {60.f, 60.f, 60.f, 60.f};   // 400 above the long black
    refMeta.blackLevel = {64.f, 64.f, 64.f, 64.f};
    longMeta.whiteLevel = refMeta.whiteLevel = 1023;
    Image<uint16_t> out;
    ASSERT_TRUE(normaliseLong(longFrame.data(), w, h, longMeta, refMeta, 4.0, budget, &out).ok());
    ASSERT_EQ(out.width(), w);
    ASSERT_EQ(out.height(), h);
    for (int i = 0; i < w * h; ++i) EXPECT_EQ(out.data()[i], 164) << i;   // blacks swapped would give 159
    EXPECT_EQ(budget.current(), size_t(w) * h * sizeof(uint16_t));
    EXPECT_EQ(normaliseLong(longFrame.data(), w, h, longMeta, refMeta, 0.0, budget, &out).code, StatusCode::kInvalidInput);
}

// Long frame rendered at actualRatio, metadata saying 4.
BracketRun ratioCase(SyntheticSpec spec, double actualRatio, MemoryBudget& budget, Bracket* keep = nullptr,
                     const BracketParams& params = {}) {
    LongFrameSpec ls;
    ls.ratio = actualRatio;
    Bracket b = makeBracket(spec, ls);
    b.longMeta.exposureNs = b.base.frames.front().exposureNs * 4;
    BracketRun r = runBracket(b, budget, params);
    if (keep) *keep = std::move(b);
    return r;
}

// Nominal 4, actual 3.6: the first, nominal-normalised l' is 10% darker than the reference, which moves a third or more
// of the tiles of a non-flat scene up the local gradient (first measurement 3.68 smooth, 3.65 textured, both inside the
// 10% tolerance); re-aligning with the measured ratio removes that bias. 3.6 is exactly 10% off, so whether the warning
// fires depends on the last digits of the median: it is expected exactly when |measured / 4 - 1| > 0.1. The same holds
// for the zero-field seed (seeded when it reads more than 10% off), so either the seed or a re-alignment corrects it.
void expectRatioMeasured(const BracketRun& r) {
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    EXPECT_DOUBLE_EQ(r.stats.nominalRatio, 4.0);
    ASSERT_TRUE(r.stats.measuredRatio.has_value());
    EXPECT_NEAR(*r.stats.measuredRatio, 3.6, 0.02 * 3.6);
    EXPECT_TRUE(r.stats.seeded || r.stats.realigned);
    EXPECT_GE(r.stats.ratioSamples, size_t(1000));
    EXPECT_DOUBLE_EQ(r.stats.ratioUsed, *r.stats.measuredRatio);
    EXPECT_EQ(r.stats.ratioSource, "measured");
    EXPECT_TRUE(r.stats.converged);
    const bool warn = std::fabs(*r.stats.measuredRatio / 4.0 - 1) > 0.1;
    ASSERT_EQ(r.stats.warnings.size(), size_t(warn ? 1 : 0)) << *r.stats.measuredRatio;
    if (warn) EXPECT_EQ(r.stats.warnings[0].rfind("exposure ratio measured", 0), size_t(0)) << r.stats.warnings[0];
}

TEST(Bracket, RatioMeasured) {
    MemoryBudget budget(kBudget);
    expectRatioMeasured(ratioCase(baseSpec(100, 8), 3.6, budget));   // the default smooth scene
}

TEST(Bracket, RatioMeasuredTextured) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(100, 8);
    spec.textured = true;
    expectRatioMeasured(ratioCase(spec, 3.6, budget));
}

TEST(Bracket, RatioMeasuredFlat) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(100, 8);
    spec.flat = true;
    expectRatioMeasured(ratioCase(spec, 3.6, budget));
}

// Within 2% of the normalisation ratio: no re-alignment, no warning.
TEST(Bracket, RatioCloseToNominalNotRealigned) {
    MemoryBudget budget(kBudget);
    const BracketRun r = ratioCase(baseSpec(100, 8), 3.94, budget);   // 1.5% below nominal
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    ASSERT_TRUE(r.stats.measuredRatio.has_value());
    EXPECT_NEAR(*r.stats.measuredRatio, 3.94, 0.02 * 3.94);
    EXPECT_FALSE(r.stats.realigned);
    EXPECT_EQ(r.stats.alignPasses, 1);
    EXPECT_EQ(r.stats.ratioSource, "measured");
    EXPECT_TRUE(r.stats.warnings.empty());
}

// 5% off: inside the 10% ratio tolerance (no warning) but re-aligned, since the 2% re-alignment threshold is separate.
TEST(Bracket, RatioWithinToleranceRealignedWithoutWarning) {
    MemoryBudget budget(kBudget);
    const BracketRun r = ratioCase(baseSpec(100, 8), 3.8, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    ASSERT_TRUE(r.stats.measuredRatio.has_value());
    EXPECT_NEAR(*r.stats.measuredRatio, 3.8, 0.02 * 3.8);
    EXPECT_TRUE(r.stats.realigned);
    EXPECT_TRUE(r.stats.warnings.empty());
}

// Actual 3.2 against nominal 4 on the textured scene with the seed off (ratioTolerance 0.5, so the zero-field reading of
// 3.2 is not used): the first measurement reads 3.60; it takes 3 re-alignments to converge.
TEST(Bracket, RatioLargeMismatchConverges) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(100, 8);
    spec.textured = true;
    BracketParams params;
    params.ratioTolerance = 0.5;
    const BracketRun r = ratioCase(spec, 3.2, budget, nullptr, params);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    ASSERT_TRUE(r.stats.measuredRatio.has_value());
    EXPECT_NEAR(*r.stats.measuredRatio, 3.2, 0.02 * 3.2);
    EXPECT_FALSE(r.stats.seeded);
    EXPECT_GE(r.stats.alignPasses, 3);
    EXPECT_TRUE(r.stats.converged);
    EXPECT_TRUE(r.stats.warnings.empty());   // 20% off is inside the 50% tolerance
}

// Actual 2.4 against nominal 4 on the textured scene with the seed off (ratioTolerance 1): the passes approach 2.4 but
// the last re-alignment still moves the measurement by more than 2% from the ratio it was normalised with, so the cap of
// 4 passes stops the loop: not converged, with a warning of its own. The last measurement is still used.
TEST(Bracket, RatioPassCapNotConverged) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(100, 8);
    spec.textured = true;
    BracketParams params;
    params.ratioTolerance = 1.0;
    const BracketRun r = ratioCase(spec, 2.4, budget, nullptr, params);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    ASSERT_TRUE(r.stats.measuredRatio.has_value());
    EXPECT_NEAR(*r.stats.measuredRatio, 2.4, 0.02 * 2.4);
    EXPECT_FALSE(r.stats.seeded);
    EXPECT_EQ(r.stats.alignPasses, 4);
    EXPECT_FALSE(r.stats.converged);
    EXPECT_DOUBLE_EQ(r.stats.ratioUsed, *r.stats.measuredRatio);
    ASSERT_EQ(r.stats.warnings.size(), size_t(1));
    EXPECT_EQ(r.stats.warnings[0].rfind("exposure ratio did not converge: measured ", 0), size_t(0)) << r.stats.warnings[0];
    EXPECT_NE(r.stats.warnings[0].find("after 4 alignment passes"), std::string::npos) << r.stats.warnings[0];
}

// Review m1: a long frame much brighter than nominal (6 against 4) used to align wrongly and stop at 5.34, not converged.
// The zero-field seed reads about 6, so the first normalisation is already right.
TEST(Bracket, RatioBrighterThanNominalSeeded) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(100, 8);
    spec.textured = true;
    const BracketRun r = ratioCase(spec, 6.0, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    ASSERT_TRUE(r.stats.measuredRatio.has_value());
    EXPECT_NEAR(*r.stats.measuredRatio, 6.0, 0.02 * 6.0);
    EXPECT_TRUE(r.stats.seeded);
    EXPECT_TRUE(r.stats.converged);
    ASSERT_EQ(r.stats.warnings.size(), size_t(1));
    EXPECT_EQ(r.stats.warnings[0].rfind("exposure ratio measured", 0), size_t(0)) << r.stats.warnings[0];
}

// Brighter and darker than nominal 4, smooth and textured: within 2% and converged (the review's sweep).
TEST(Bracket, RatioSweep) {
    for (int textured = 0; textured < 2; ++textured)
        for (double actual : {2.4, 3.2, 5.0, 5.5, 6.0, 7.0, 7.5}) {
            MemoryBudget budget(kBudget);
            SyntheticSpec spec = baseSpec(100, 8);
            spec.textured = textured != 0;
            const BracketRun r = ratioCase(spec, actual, budget);
            ASSERT_TRUE(r.status.ok()) << r.status.message;
            ASSERT_TRUE(r.stats.measuredRatio.has_value()) << actual;
            EXPECT_NEAR(*r.stats.measuredRatio, actual, 0.02 * actual) << "textured " << textured << " actual " << actual;
            EXPECT_TRUE(r.stats.converged) << "textured " << textured << " actual " << actual;
        }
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

// Flat 30 DN before the colour gains, ratio 4. The noise-optimal long weight (spec 6.3) at clean signal s is
// v_m / (v_l + v_m) with v_l = (a r s + b) / r^2 = s / 8 + 1 / 4 and v_m = (a s + b) / N. With N = 8 that is below 0.5
// for every s > 4 DN (about 0.37 here): the long frame lowers the noise without taking the majority weight. With N = 3
// (fewer frames than the ratio) it is about 0.6 and the long frame dominates.
void fusionLowersNoise(int baseFrames) {
    MemoryBudget budget(kBudget);
    SyntheticSpec spec = baseSpec(30, baseFrames);
    spec.flat = true;
    Bracket b = makeBracket(spec, LongFrameSpec{});
    BracketRun r = runBracket(b, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    const Moments fused = residual(r.merged.data(), b.clean, kAll);
    const Moments base = residual(r.baseOnly.data(), b.clean, kAll);
    EXPECT_LE(fused.variance, 0.8 * base.variance) << fused.variance << " vs " << base.variance;
    // Compare with the clean frame's mean (30 DN before the gains G 0.8, B 0.6, R 1.0).
    EXPECT_NEAR(fused.mean, meanOf(b.clean), 0.5);
    double minW = 0, maxW = 0;
    const double heavy = expectedHeavyFraction(30, 4.0, baseFrames, &minW, &maxW);
    // Every CFA site's expected weight is at least 0.08 from 0.5, so per-pixel noise in the weight rarely crosses it.
    ASSERT_TRUE(maxW < 0.42 || minW > 0.58) << minW << " .. " << maxW;
    EXPECT_NEAR(r.stats.longWeightFraction, heavy, 0.1) << "expected w " << minW << " .. " << maxW;
    EXPECT_EQ(r.stats.clippedFraction, 0.0);
    // merged is replaced by fused of the same size; the transients (normalised long, long pyramid, field) and the
    // reference pyramid (released after alignment) are gone.
    EXPECT_EQ(r.budgetAfter, r.budgetBefore - pyramidBytes(kW, kH));
}

TEST(Bracket, FusionLowersNoise) { fusionLowersNoise(3); }

TEST(Bracket, FusionLowersNoiseEightFrames) { fusionLowersNoise(8); }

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

// One raw value of four at the clip level zeroes the long weight of the whole quad.
TEST(Bracket, PartiallyClippedQuad) {
    const int w = 64, h = 64;
    std::vector<float> merged(size_t(w) * h, 23.f);         // long 160 raw = 24 in base units: D = 1, c = 1
    std::vector<uint16_t> raw(size_t(w) * h, 160);
    raw[size_t(11) * w + 21] = 1000;                        // quad (10, 5), pixel (1, 1)
    const Direct d = fuseDirect(merged, raw, w, h);
    ASSERT_EQ(d.err, 0);
    EXPECT_EQ(d.counts[1], 1);
    for (int y = 10; y < 12; ++y)
        for (int x = 20; x < 22; ++x) EXPECT_EQ(d.fused[size_t(y) * w + x], 23.f) << x << ", " << y;
    // Far from it the long frame is used: w = 1.9375 / (3.25 + 1.9375), fused = 23 + w.
    EXPECT_NEAR(d.fused[size_t(40) * w + 50], 23.f + 1.9375f / (3.25f + 1.9375f), 1e-4f);
}

// Left half clipped, right half not: exactly the clipped quads get weight 0; one column of unclipped quads next to them
// is rejected by the motion test (its 3x3 window holds clipped quads), the rest keeps the long frame.
TEST(Bracket, ClipBoundary) {
    const int w = 64, h = 64;
    std::vector<float> merged(size_t(w) * h, 23.f);
    std::vector<uint16_t> raw(size_t(w) * h, 160);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < 32; ++x) raw[size_t(y) * w + x] = 1000;
    const Direct d = fuseDirect(merged, raw, w, h);
    ASSERT_EQ(d.err, 0);
    EXPECT_EQ(d.counts[1], 16 * 32);   // quads u < 16
    EXPECT_EQ(d.counts[2], 32);        // column u = 16
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            const float f = d.fused[size_t(y) * w + x];
            if (x < 34) {
                EXPECT_EQ(f, 23.f) << x << ", " << y;
            } else {
                EXPECT_GT(f, 23.2f) << x << ", " << y;
            }
        }
}

// Clipping is judged on raw DN: raw 930 is at least 0.9 x 1023 = 920.7 although 930 - 64 = 866 is below it.
TEST(Bracket, ClipJudgedOnRawDn) {
    const int w = 64, h = 64;
    {
        std::vector<float> merged(size_t(w) * h, 216.f);    // (930 - 64) / 4 = 216.5: no motion
        const Direct d = fuseDirect(merged, std::vector<uint16_t>(size_t(w) * h, 930), w, h);
        ASSERT_EQ(d.err, 0);
        EXPECT_EQ(d.counts[1], (w / 2) * (h / 2));
        for (float f : d.fused) ASSERT_EQ(f, 216.f);
    }
    {
        std::vector<float> merged(size_t(w) * h, 213.5f);   // raw 920 < 920.7: (920 - 64) / 4 = 214
        const Direct d = fuseDirect(merged, std::vector<uint16_t>(size_t(w) * h, 920), w, h);
        ASSERT_EQ(d.err, 0);
        EXPECT_EQ(d.counts[1], 0);
        EXPECT_EQ(d.counts[2], 0);
        EXPECT_GT(d.fused[size_t(32) * w + 32], 213.6f);
    }
    // Through bracketMerge, whose clip level is clipFraction x whiteLevel in raw DN.
    for (const int value : {930, 915}) {
        MemoryBudget budget(kBudget);
        SyntheticSpec spec = baseSpec(200, 8);
        spec.flat = true;
        Bracket b = makeBracket(spec, LongFrameSpec{});
        std::fill(b.longPixels.begin(), b.longPixels.end(), uint16_t(value));
        BracketRun r = runBracket(b, budget);
        ASSERT_TRUE(r.status.ok()) << r.status.message;
        EXPECT_EQ(r.stats.clippedFraction, value == 930 ? 1.0 : 0.0) << value;
        if (value == 930)
            for (size_t i = 0; i < r.baseOnly.size(); ++i) ASSERT_EQ(r.merged.data()[i], r.baseOnly[i]) << i;
    }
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
