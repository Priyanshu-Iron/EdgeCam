// runPipeline with a bracket (M3 spec 6.3 and 6.4): the long frame fused after the base merge, the report's bracket keys
// and timings, the stage estimates against the tracked peak, the budget refusal with a long frame, and the carried checks
// (undefined ratio, referenceRule and framesAvailable on early errors).
#include <gtest/gtest.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "edgecam/calibration.h"
#include "edgecam/params.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "synthetic.h"

using namespace edgecam;
using namespace edgecam::testing;
using nlohmann::json;

namespace {

constexpr int kW = 512, kH = 384;
constexpr int kMargin = 32;
constexpr double kSpan = 1023.0 - 64.0;   // synthetic white - black

SyntheticSpec staticSpec(int frames, double meanDn = 30) {
    SyntheticSpec s;
    s.width = kW;
    s.height = kH;
    s.frames = frames;
    s.meanDn = meanDn;
    s.textured = true;
    return s;
}

Calibration calibrationFor(const SyntheticSpec& spec, const std::string& name) {
    const std::string dir = writeSyntheticCalibration(spec, makeTempDir(name));
    CalibrationLoad load = loadCalibration(dir);
    EXPECT_EQ(load.error, CalibrationError::kNone) << load.message;
    return load.calibration.value_or(Calibration{});
}

json reportOf(const PipelineOutput& out) {
    json r = json::parse(out.reportJson, nullptr, false);
    EXPECT_FALSE(r.is_discarded()) << out.reportJson;
    return r;
}

bool contains(const std::string& s, const std::string& part) { return s.find(part) != std::string::npos; }

bool hasWarningStarting(const json& r, const std::string& prefix) {
    for (const auto& w : r["warnings"])
        if (w.get<std::string>().rfind(prefix, 0) == 0) return true;
    return false;
}

SyntheticBurst withLong(const SyntheticSpec& spec, double ratio = 4.0) {
    SyntheticBurst b = makeSyntheticBurst(spec);
    LongFrameSpec ls;
    ls.ratio = ratio;
    appendLongFrame(b, spec, ls);
    return b;
}

ModeParams bracketOff(ModeParams p = {}) {
    EXPECT_TRUE(applyParamsJson(R"({"bracket":{"enabled":false}})", &p).ok());
    return p;
}

// RMS of (linear output in DN above black) - clean over the interior.
double interiorRms(const LinearOutput& lin, const std::vector<float>& clean) {
    double s2 = 0;
    size_t n = 0;
    for (int y = kMargin; y < kH - kMargin; ++y)
        for (int x = kMargin; x < kW - kMargin; ++x) {
            const size_t i = size_t(y) * kW + x;
            const double d = double(lin.pixels[i]) * kSpan / 65535.0 - clean[i];
            s2 += d * d;
            ++n;
        }
    return std::sqrt(s2 / double(n));
}

}  // namespace

TEST(BracketPipeline, EndToEnd) {
    const SyntheticSpec spec = staticSpec(8);
    const Calibration cal = calibrationFor(spec, "bracket_pipeline_e2e");
    SyntheticBurst b = withLong(spec);
    const std::vector<float> clean = b.cleanReference;
    SyntheticBurst off = withLong(spec);

    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    const json& br = r["bracket"];
    EXPECT_EQ(br["present"], true);
    EXPECT_EQ(br["used"], true);
    EXPECT_EQ(br["longIndex"], 8);
    EXPECT_NEAR(br["nominalRatio"].get<double>(), 4.0, 1e-9);
    EXPECT_EQ(br["ratioSource"], "measured");
    ASSERT_TRUE(br["measuredRatio"].is_number()) << br;
    EXPECT_NEAR(br["measuredRatio"].get<double>(), 4.0, 0.02 * 4.0);
    EXPECT_EQ(br["ratioUsed"], br["measuredRatio"]);
    for (const char* k : {"longWeightFraction", "clippedFraction", "motionRejectedFraction"}) {
        ASSERT_TRUE(br[k].is_number()) << k;
        EXPECT_GE(br[k].get<double>(), 0.0) << k;
        EXPECT_LE(br[k].get<double>(), 1.0) << k;
    }
    EXPECT_GT(br["longWeightFraction"].get<double>(), 0.0);
    EXPECT_TRUE(br["realigned"].is_boolean());
    EXPECT_TRUE(br["seeded"].is_boolean());
    EXPECT_GE(br["alignPasses"].get<int>(), 1);
    EXPECT_EQ(br["converged"], true);
    EXPECT_GT(r["timingsMs"]["bracketAlign"].get<double>(), 0.0);
    EXPECT_GT(r["timingsMs"]["bracketFuse"].get<double>(), 0.0);
    EXPECT_FALSE(hasWarningStarting(r, "long frame ignored")) << r["warnings"];
    EXPECT_EQ(r["framesUsed"], json({0, 1, 2, 3, 4, 5, 6, 7}));
    EXPECT_EQ(r["framesMerged"], 8);
    EXPECT_EQ(r["burst"]["framesAvailable"], 8);
    EXPECT_EQ(r["burst"]["buildFingerprint"], "synthetic/fingerprint");
    ASSERT_TRUE(out.linear.has_value());
    ASSERT_TRUE(out.finished.has_value());

    const PipelineOutput outOff = runPipeline(std::move(off.input), &cal, bracketOff());
    ASSERT_TRUE(outOff.status.ok()) << outOff.status.message;
    const double rmsBracket = interiorRms(*out.linear, clean), rmsOff = interiorRms(*outOff.linear, clean);
    EXPECT_LT(rmsBracket, rmsOff) << rmsBracket << " vs " << rmsOff;
}

TEST(BracketPipeline, Disabled) {
    const SyntheticSpec spec = staticSpec(8);
    const Calibration cal = calibrationFor(spec, "bracket_pipeline_disabled");
    SyntheticBurst b = withLong(spec);
    SyntheticBurst baseOnly = makeSyntheticBurst(spec);   // the same base frames, no long frame

    const ModeParams off = bracketOff();
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, off);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["bracket"]["present"], true);
    EXPECT_EQ(r["bracket"]["used"], false);
    EXPECT_EQ(r["bracket"]["longIndex"], 8);
    EXPECT_FALSE(hasWarningStarting(r, "long frame ignored")) << r["warnings"];
    EXPECT_EQ(r["timingsMs"]["bracketAlign"], 0.0);
    EXPECT_EQ(r["timingsMs"]["bracketFuse"], 0.0);
    // The long frame is excluded at selection: the estimate has no long frame in it.
    EXPECT_EQ(r["estimatedPeakBytes"].get<size_t>(), estimatePeakBytes(kW, kH, 8, 0, off));

    const PipelineOutput ref = runPipeline(std::move(baseOnly.input), &cal, off);
    ASSERT_TRUE(ref.status.ok()) << ref.status.message;
    ASSERT_TRUE(out.linear.has_value());
    ASSERT_TRUE(ref.linear.has_value());
    EXPECT_TRUE(out.linear->pixels == ref.linear->pixels);
}

TEST(BracketPipeline, NoLongFrameUnchanged) {
    const SyntheticSpec spec = staticSpec(8);
    const Calibration cal = calibrationFor(spec, "bracket_pipeline_nolong");
    SyntheticBurst a = makeSyntheticBurst(spec), b = makeSyntheticBurst(spec);
    ASSERT_EQ(a.input.shutterTimestampNs, 0);
    const ModeParams on;
    const PipelineOutput outOn = runPipeline(std::move(a.input), &cal, on);
    const PipelineOutput outOff = runPipeline(std::move(b.input), &cal, bracketOff());
    ASSERT_TRUE(outOn.status.ok()) << outOn.status.message;
    ASSERT_TRUE(outOff.status.ok()) << outOff.status.message;
    const json r = reportOf(outOn);
    EXPECT_EQ(r["bracket"], json({{"present", false}}));
    // Every timing key is always written (M2); the bracket ones are 0 when bracketing did not run.
    EXPECT_EQ(r["timingsMs"]["bracketAlign"], 0.0);
    EXPECT_EQ(r["timingsMs"]["bracketFuse"], 0.0);
    EXPECT_EQ(r["estimatedPeakBytes"].get<size_t>(), estimatePeakBytes(kW, kH, 8, on));
    ASSERT_TRUE(outOn.linear && outOff.linear && outOn.finished && outOff.finished);
    EXPECT_TRUE(outOn.linear->pixels == outOff.linear->pixels);
    EXPECT_TRUE(outOn.finished->rgb == outOff.finished->rgb);
}

TEST(BracketPipeline, TrackedWithinEstimate) {
    const SyntheticSpec spec = staticSpec(8);
    const Calibration cal = calibrationFor(spec, "bracket_pipeline_tracked");
    const ModeParams params;
    const PipelineOutput out = runPipeline(std::move(withLong(spec).input), &cal, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["bracket"]["used"], true);
    EXPECT_EQ(r["estimatedPeakBytes"].get<size_t>(), estimatePeakBytes(kW, kH, 8, 1, params));
    EXPECT_LE(r["trackedPeakBytes"].get<size_t>(), r["estimatedPeakBytes"].get<size_t>());
}

// Stage C on its own: one base frame and no finish, so stage C is the largest tracked stage. The tracked peak is within
// the stage C estimate and close to it (the estimate counts the same allocations).
TEST(BracketPipeline, StageCTracked) {
    const SyntheticSpec spec = staticSpec(1);
    ModeParams params;
    params.produceLinear = false;
    params.produceFinished = false;
    SyntheticBurst b = withLong(spec);
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    ASSERT_EQ(r["bracket"]["used"], true);
    const PeakStages st = estimatePeakStages(kW, kH, 1, 1, params);
    ASSERT_GT(st.c, st.a);
    const size_t tracked = r["trackedPeakBytes"].get<size_t>();
    EXPECT_LE(tracked, st.c);
    EXPECT_GE(double(tracked), 0.99 * double(st.c));
}

// The brief's 10 MB on 8 + 1 frames fits (estimate 9,078,672 bytes, stage B with the gain map), so the refusal is checked on 30 + 1 frames
// against 9,500,000 bytes: A(31) = 399,816 x 31 + 1,035,456 = 13,429,752; with the long frame at most 20 base frames fit
// (A(21) = 9,431,592), without it 21 (Pipeline.BudgetRefusal).
TEST(BracketPipeline, BudgetMessage) {
    SyntheticSpec spec = staticSpec(30);
    spec.noise = false;
    ModeParams params;
    params.maxFrames = 30;
    params.memoryBudgetBytes = 9'500'000;
    EXPECT_EQ(estimatePeakBytes(kW, kH, 30, 1, params), 13'429'752u);
    EXPECT_EQ(maxFramesWithinBudget(kW, kH, 1, params), 20);
    EXPECT_EQ(maxFramesWithinBudget(kW, kH, 0, params), 21);
    const Calibration cal = calibrationFor(spec, "bracket_pipeline_budget");

    PipelineOutput out = runPipeline(std::move(withLong(spec).input), &cal, params);
    EXPECT_EQ(out.status.code, StatusCode::kBudgetExceeded);
    EXPECT_TRUE(contains(out.status.message, "13429752")) << out.status.message;
    EXPECT_TRUE(contains(out.status.message, "9500000")) << out.status.message;
    EXPECT_TRUE(contains(out.status.message, "for 30 frames and a long frame")) << out.status.message;
    EXPECT_TRUE(contains(out.status.message, "at most 20 frames with the long frame")) << out.status.message;
    json r = reportOf(out);
    EXPECT_EQ(r["estimatedPeakBytes"], 13'429'752u);
    EXPECT_EQ(r["trackedPeakBytes"], 0u);

    EXPECT_TRUE(contains(out.status.message, "with bracketing off it would not fit either (estimated peak 13029936 bytes)"))
        << out.status.message;

    // With bracketing off the long frame is not counted.
    out = runPipeline(std::move(withLong(spec).input), &cal, bracketOff(params));
    EXPECT_EQ(out.status.code, StatusCode::kBudgetExceeded);
    EXPECT_TRUE(contains(out.status.message, "at most 21 frames")) << out.status.message;
    EXPECT_FALSE(contains(out.status.message, "bracketing off")) << out.status.message;

    // Between A(30) = 13,029,936 and A(31): only the long frame tips it over, and the message says so (review m4).
    ModeParams tight = params;
    tight.memoryBudgetBytes = 13'200'000;
    out = runPipeline(std::move(withLong(spec).input), &cal, tight);
    EXPECT_EQ(out.status.code, StatusCode::kBudgetExceeded);
    EXPECT_TRUE(contains(out.status.message, "at most 29 frames with the long frame")) << out.status.message;
    EXPECT_TRUE(contains(out.status.message, "with bracketing off it would fit (estimated peak 13029936 bytes)"))
        << out.status.message;

    // Stage B alone over the budget: no base frame count fits with or without the long frame.
    ModeParams tiny = params;
    tiny.memoryBudgetBytes = 9'000'000;
    out = runPipeline(std::move(withLong(spec).input), &cal, tiny);
    EXPECT_EQ(out.status.code, StatusCode::kBudgetExceeded);
    EXPECT_TRUE(contains(out.status.message, "at most 0 frames with the long frame")) << out.status.message;
    EXPECT_TRUE(contains(out.status.message, "with bracketing off it would not fit either")) << out.status.message;
}

// Review m2: a burst with a long frame that fails a later check still reports the long frame.
TEST(BracketPipeline, PresentOnLaterRefusal) {
    SyntheticSpec spec = staticSpec(3);
    spec.width = 128;
    spec.height = 96;
    SyntheticBurst b = withLong(spec);
    b.input.frames[1].exposureNs = spec.exposureNs * 102 / 100;   // mixed base exposures, checked before the ratio
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, ModeParams{});
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(out.status.message, "base frames have mixed exposures")) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["bracket"]["present"], true) << r["bracket"];
    EXPECT_EQ(r["bracket"]["longIndex"], 3);
    EXPECT_EQ(r["bracket"]["used"], false);
}

// Review m3: hot pixels are counted per position, the base frames in hotPixels.corrected (the M2 unit) and the long
// frame, at its own (4x longer) exposure, in hotPixels.correctedLong. Pixel A (offset) is hot at both exposures; pixel B
// (dark current only) is hot only at the long exposure.
TEST(BracketPipeline, HotPixelsCountedPerFrameSet) {
    const SyntheticSpec spec = staticSpec(3);
    Calibration cal = calibrationFor(spec, "bracket_pipeline_hot");
    HotPixel a, b;
    a.x = 100, a.y = 100, a.offsetDn100 = 2;        // 32 DN at ISO 1600 at any exposure
    b.x = 201, b.y = 150, b.rateDnPerS100 = 30;     // 16 x 30 x t: 4.8 DN at 10 ms, 19.2 DN at 40 ms
    cal.hotPixels = {a, b};
    ModeParams params;
    params.produceFinished = false;
    const PipelineOutput out = runPipeline(std::move(withLong(spec).input), &cal, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["hotPixels"]["corrected"], 1) << r["hotPixels"];
    EXPECT_EQ(r["hotPixels"]["correctedLong"], 2) << r["hotPixels"];

    // Without a long frame, M2's report: no correctedLong.
    const PipelineOutput base = runPipeline(std::move(makeSyntheticBurst(spec).input), &cal, params);
    ASSERT_TRUE(base.status.ok()) << base.status.message;
    const json rb = reportOf(base);
    EXPECT_EQ(rb["hotPixels"]["corrected"], 1);
    EXPECT_FALSE(rb["hotPixels"].contains("correctedLong")) << rb["hotPixels"];
}

TEST(BracketPipeline, Uncalibrated) {
    const SyntheticSpec spec = staticSpec(8);
    ModeParams params;
    params.produceFinished = false;
    SyntheticBurst b = withLong(spec);
    for (const FrameMetadata& m : b.input.frames) ASSERT_TRUE(m.halNoiseProfile.has_value());
    SyntheticBurst noisy = b, missing = b;

    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["calibration"], "none");
    EXPECT_EQ(r["bracket"]["used"], true);
    EXPECT_EQ(r["bracket"]["ratioSource"], "measured");

    // The long frame's noise comes from its own profile: a much noisier profile lowers its weight.
    std::array<double, 8>& prof = *noisy.input.frames.back().halNoiseProfile;
    for (double& v : prof) v *= 64;
    const PipelineOutput outNoisy = runPipeline(std::move(noisy.input), nullptr, params);
    ASSERT_TRUE(outNoisy.status.ok()) << outNoisy.status.message;
    EXPECT_LT(reportOf(outNoisy)["bracket"]["longWeightFraction"].get<double>(),
              0.5 * r["bracket"]["longWeightFraction"].get<double>());

    // Without a calibration the long frame needs a profile of its own.
    missing.input.frames.back().halNoiseProfile.reset();
    const PipelineOutput refused = runPipeline(std::move(missing.input), nullptr, params);
    EXPECT_EQ(refused.status.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(refused.status.message, "no calibration and no HAL noise profile (frame 8)")) << refused.status.message;
}

// Carried from Task 1: a zero exposure or ISO makes the nominal ratio undefined (inf or NaN), which is refused.
TEST(BracketPipeline, UndefinedRatioRefused) {
    SyntheticSpec spec = staticSpec(3);
    spec.width = 128;
    spec.height = 96;
    ModeParams params;
    params.produceFinished = false;
    for (int which = 0; which < 4; ++which) {
        SyntheticBurst b = withLong(spec);
        for (FrameMetadata& m : b.input.frames) {
            const bool isLong = m.role == FrameRole::kLong;
            if (which == 0 && !isLong) m.exposureNs = 0;
            if (which == 1 && !isLong) m.iso = 0;
            if (which == 2 && isLong) m.exposureNs = 0;
            if (which == 3 && isLong) m.iso = 0;
        }
        const PipelineOutput out = runPipeline(std::move(b.input), nullptr, params);
        EXPECT_EQ(out.status.code, StatusCode::kInvalidInput) << which;
        EXPECT_TRUE(contains(out.status.message, "exposure and ISO must be positive")) << which << ": " << out.status.message;
    }
}

// Carried from Task 1: referenceRule is written once decided (null before); framesAvailable counts base frames only,
// also on early errors.
TEST(BracketPipeline, EarlyErrorReport) {
    SyntheticSpec spec = staticSpec(3);
    spec.width = 128;
    spec.height = 96;
    ModeParams params;
    params.maxFrames = 0;
    const PipelineOutput out = runPipeline(std::move(withLong(spec).input), nullptr, params);
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    const json r = reportOf(out);
    EXPECT_TRUE(r["referenceRule"].is_null()) << r["referenceRule"];
    EXPECT_EQ(r["burst"]["framesAvailable"], 3);

    ModeParams ok;
    ok.produceFinished = false;
    const PipelineOutput good = runPipeline(std::move(withLong(spec).input), nullptr, ok);
    ASSERT_TRUE(good.status.ok()) << good.status.message;
    EXPECT_EQ(reportOf(good)["referenceRule"], "first3");
}
