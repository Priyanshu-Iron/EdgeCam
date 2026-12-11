// Blur rescue, the sharpestAll reference rule and per-frame merge weights in runPipeline (M4 spec 6.4, 6.5, Task 5).
#include <gtest/gtest.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <random>
#include <string>
#include <utility>
#include <vector>

#include <nlohmann/json.hpp>

#include "edgecam/params.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "noise_model.h"
#include "sharpness.h"
#include "synthetic.h"

using namespace edgecam;
using namespace edgecam::testing;
using nlohmann::json;

namespace {

constexpr double kSpan = 1023.0 - 64.0;   // synthetic white - black

SyntheticSpec staticSpec(int frames) {
    SyntheticSpec s;
    s.width = 512;
    s.height = 384;
    s.frames = frames;
    s.textured = true;
    s.a = 0.5;
    s.b = 4.0;
    return s;
}

ModeParams paramsFrom(const std::string& text) {
    ModeParams p;
    const Status s = applyParamsJson(text, &p);
    EXPECT_TRUE(s.ok()) << s.message;
    return p;
}

const char* kRescue = R"({"referenceRule":"sharpestAll","blurRescue":{"enabled":true}})";

json reportOf(const PipelineOutput& out) {
    json r = json::parse(out.reportJson, nullptr, false);
    EXPECT_FALSE(r.is_discarded()) << out.reportJson;
    return r;
}

double interiorRms(const LinearOutput& lin, const std::vector<float>& clean, int margin) {
    double sum = 0;
    size_t n = 0;
    for (int y = margin; y < lin.height - margin; ++y)
        for (int x = margin; x < lin.width - margin; ++x) {
            const size_t i = size_t(y) * size_t(lin.width) + size_t(x);
            const double e = lin.pixels[i] / 65535.0 * kSpan - clean[i];
            sum += e * e;
            ++n;
        }
    return std::sqrt(sum / double(n));
}

// Camera shake blurs the scene before the sensor adds noise; blurFrameHorizontally on a noisy frame would also average
// its noise away (a blurred frame k times less noisy). So: blur the clean frames, then add the noise a s + b.
// blurs: (frame, k) pairs.
SyntheticBurst blurredBeforeNoise(SyntheticSpec spec, const std::vector<std::pair<int, int>>& blurs) {
    spec.noise = false;
    SyntheticBurst b = makeSyntheticBurst(spec);
    for (const auto& [f, k] : blurs) blurFrameHorizontally(b, f, k);
    std::mt19937 rng(spec.seed + 1000);
    std::normal_distribution<double> gauss(0.0, 1.0);
    for (uint16_t& v : b.input.pixels) {
        const double s = std::max(0.0, double(v) - 64.0);
        v = uint16_t(std::lround(std::clamp(double(v) + std::sqrt(spec.a * s + spec.b) * gauss(rng), 0.0, 1023.0)));
    }
    return b;
}

SyntheticBurst blurredBeforeNoise(const SyntheticSpec& spec, const std::vector<int>& blurred, int k) {
    std::vector<std::pair<int, int>> blurs;
    for (int f : blurred) blurs.emplace_back(f, k);
    return blurredBeforeNoise(spec, blurs);
}

std::vector<int> rejectedIndices(const json& r) {
    std::vector<int> out;
    for (const json& f : r["blurRescue"]["frames"])
        if (f["rejected"].get<bool>()) out.push_back(f["index"].get<int>());
    return out;
}

}  // namespace

TEST(BlurPipeline, RejectsBlurredFrames) {
    const SyntheticSpec spec = staticSpec(8);
    SyntheticBurst b = blurredBeforeNoise(spec, {2, 5}, 5);
    SyntheticBurst plain = b;
    const std::vector<float> clean = b.cleanReference;

    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, paramsFrom(kRescue));
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    const json& br = r["blurRescue"];
    EXPECT_EQ(br["enabled"], true);
    EXPECT_EQ(br["applied"], true);
    EXPECT_TRUE(br["skippedReason"].is_null());
    ASSERT_EQ(br["frames"].size(), 8u);
    for (size_t i = 0; i < 8; ++i) {
        const json& f = br["frames"][i];
        EXPECT_EQ(f["index"], int(i));
        for (const char* k : {"energy", "noise", "corrected", "relative", "weight"}) EXPECT_TRUE(f[k].is_number()) << k;
    }
    EXPECT_EQ(rejectedIndices(r), (std::vector<int>{2, 5}));
    EXPECT_EQ(br["rejectedCount"], 2);
    EXPECT_EQ(br["framesMerged"], 6);
    EXPECT_EQ(r["framesMerged"], 6);
    EXPECT_EQ(r["referenceRule"], "sharpestAll");
    const int ref = r["referenceIndex"].get<int>();
    EXPECT_NE(ref, 2);
    EXPECT_NE(ref, 5);
    EXPECT_EQ(r["alignment"].size(), 5u);   // the kept alternates only
    for (const json& a : r["alignment"]) {
        EXPECT_NE(a["frameIndex"], 2);
        EXPECT_NE(a["frameIndex"], 5);
    }
    EXPECT_GT(r["timingsMs"]["sharpness"].get<double>(), 0.0);

    // Review M3: a loose quality bound at moderate blur. Measured 3.73 against 3.65 (the M2 merge still uses the
    // blurred frames' low frequencies); a regression in the rescue would exceed 5 %.
    const PipelineOutput def = runPipeline(std::move(plain.input), nullptr, ModeParams{});
    ASSERT_TRUE(def.status.ok()) << def.status.message;
    const double rescued = interiorRms(*out.linear, clean, 16), merged = interiorRms(*def.linear, clean, 16);
    EXPECT_LE(rescued, 1.05 * merged) << "rescue " << rescued << " default " << merged;
}

// The rescue lowers the interior RMS error against the clean frame. Measured deviation from the brief (k = 5): at
// k = 5 the M2 merge still gains from the blurred frames' low frequencies (it rejects their high ones per frequency),
// so rejecting them costs about 2 % RMS (3.73 against 3.65); at k = 9 the rescue wins (3.73 against 3.80).
TEST(BlurPipeline, RescueLowersErrorOnStrongBlur) {
    const SyntheticSpec spec = staticSpec(8);
    SyntheticBurst b = blurredBeforeNoise(spec, {2, 5}, 9);
    SyntheticBurst plain = b;
    const std::vector<float> clean = b.cleanReference;
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, paramsFrom(kRescue));
    const PipelineOutput def = runPipeline(std::move(plain.input), nullptr, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    ASSERT_TRUE(def.status.ok()) << def.status.message;
    EXPECT_EQ(rejectedIndices(reportOf(out)), (std::vector<int>{2, 5}));
    const double rescued = interiorRms(*out.linear, clean, 16), merged = interiorRms(*def.linear, clean, 16);
    EXPECT_LT(rescued, merged) << "rescue " << rescued << " default " << merged;
}

TEST(BlurPipeline, MinFramesKept) {
    SyntheticSpec spec = staticSpec(4);
    SyntheticBurst b = makeSyntheticBurst(spec);
    for (int f : {1, 2, 3}) blurFrameHorizontally(b, f, 7);
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, paramsFrom(kRescue));
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["blurRescue"]["applied"], true);
    EXPECT_EQ(r["framesMerged"], 3);
    EXPECT_EQ(r["blurRescue"]["framesMerged"], 3);
    EXPECT_EQ(rejectedIndices(r).size(), 1u);
    EXPECT_EQ(r["blurRescue"]["rejectedCount"], 1);
    EXPECT_EQ(r["referenceIndex"], 0);
}

TEST(BlurPipeline, DefaultsUnchanged) {
    const SyntheticSpec spec = staticSpec(6);
    SyntheticBurst b1 = makeSyntheticBurst(spec), b2 = makeSyntheticBurst(spec);
    const PipelineOutput o1 = runPipeline(std::move(b1.input), nullptr, ModeParams{});
    const PipelineOutput o2 =
        runPipeline(std::move(b2.input), nullptr, paramsFrom(R"({"blurRescue":{"enabled":false},"referenceRule":"auto"})"));
    ASSERT_TRUE(o1.status.ok() && o2.status.ok());
    const json r = reportOf(o1);
    EXPECT_EQ(r["blurRescue"], json({{"enabled", false}}));
    // Ruling N6: the key is always written, 0 when the stage did not run.
    EXPECT_EQ(r["timingsMs"]["sharpness"], 0.0);
    EXPECT_EQ(r["timingsMs"]["nightAdjust"], 0.0);
    EXPECT_EQ(r["referenceRule"], "first3");
    EXPECT_EQ(r["framesMerged"], 6);
    EXPECT_TRUE(o1.linear->pixels == o2.linear->pixels);
    EXPECT_TRUE(o1.finished->rgb == o2.finished->rgb);
}

TEST(BlurPipeline, TrackedWithinEstimate) {
    const SyntheticSpec spec = staticSpec(8);
    SyntheticBurst b = makeSyntheticBurst(spec);
    blurFrameHorizontally(b, 2, 5);
    blurFrameHorizontally(b, 5, 5);
    const ModeParams p = paramsFrom(kRescue);
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, p);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["estimatedPeakBytes"].get<size_t>(), estimatePeakBytes(512, 384, 8, p));
    EXPECT_LE(r["trackedPeakBytes"].get<size_t>(), r["estimatedPeakBytes"].get<size_t>());
}

TEST(BlurPipeline, Deterministic) {
    const SyntheticSpec spec = staticSpec(6);
    SyntheticBurst b1 = makeSyntheticBurst(spec), b2 = makeSyntheticBurst(spec);
    for (SyntheticBurst* b : {&b1, &b2}) blurFrameHorizontally(*b, 3, 5);
    const PipelineOutput o1 = runPipeline(std::move(b1.input), nullptr, paramsFrom(kRescue));
    const PipelineOutput o2 = runPipeline(std::move(b2.input), nullptr, paramsFrom(kRescue));
    ASSERT_TRUE(o1.status.ok() && o2.status.ok());
    EXPECT_TRUE(o1.linear->pixels == o2.linear->pixels);
    EXPECT_TRUE(o1.finished->rgb == o2.finished->rgb);
    EXPECT_EQ(reportOf(o1)["blurRescue"], reportOf(o2)["blurRescue"]);
}

// Task 4 review: sharpestReference returns a position in decision.frames; the report must carry the manifest index.
// Manifest indices 10..15: frame at position 3 (manifest 13) is the only unblurred one, positions 0 and 1 are blurred
// hard enough to be rejected.
TEST(BlurPipeline, ReferenceIsManifestIndex) {
    for (const bool rescue : {false, true}) {
        SCOPED_TRACE(rescue ? "rescue" : "sharpestAll only");
        const SyntheticSpec spec = staticSpec(6);
        SyntheticBurst b = makeSyntheticBurst(spec);
        for (int f : {0, 1}) blurFrameHorizontally(b, f, 9);
        for (int f : {2, 4, 5}) blurFrameHorizontally(b, f, 3);
        for (int n = 0; n < 6; ++n) b.input.frames[size_t(n)].manifestIndex = 10 + n;
        const ModeParams p = paramsFrom(rescue ? kRescue : R"({"referenceRule":"sharpestAll"})");
        const PipelineOutput out = runPipeline(std::move(b.input), nullptr, p);
        ASSERT_TRUE(out.status.ok()) << out.status.message;
        const json r = reportOf(out);
        EXPECT_EQ(r["referenceIndex"], 13);
        EXPECT_EQ(r["referenceRule"], "sharpestAll");
        EXPECT_EQ(r["framesUsed"], json::array({10, 11, 12, 13, 14, 15}));
        ASSERT_EQ(r["blurRescue"]["frames"].size(), 6u);
        for (int n = 0; n < 6; ++n) EXPECT_EQ(r["blurRescue"]["frames"][size_t(n)]["index"], 10 + n);
        for (const json& a : r["alignment"]) EXPECT_NE(a["frameIndex"], 13);
        if (rescue) {
            // 10 and 11 (k = 9) are rejected, 13 never; the k = 3 frames may fall either side of rejectBelow.
            const std::vector<int> rej = rejectedIndices(r);
            ASSERT_GE(rej.size(), 2u);
            EXPECT_EQ(rej[0], 10);
            EXPECT_EQ(rej[1], 11);
            EXPECT_EQ(std::count(rej.begin(), rej.end(), 13), 0);
            EXPECT_EQ(r["blurRescue"]["rejectedCount"], int(rej.size()));
            EXPECT_EQ(r["framesMerged"], 6 - int(rej.size()));
            EXPECT_EQ(r["alignment"].size(), size_t(5 - rej.size()));
        } else {
            EXPECT_EQ(r["blurRescue"]["enabled"], false);
            EXPECT_EQ(r["blurRescue"]["applied"], false);
            EXPECT_EQ(r["blurRescue"]["skippedReason"], "disabled");
            EXPECT_TRUE(rejectedIndices(r).empty());
            EXPECT_EQ(r["framesMerged"], 6);
            for (const json& f : r["blurRescue"]["frames"]) EXPECT_EQ(f["weight"], 1.0);
        }
    }
}

// sharpestAll with the rescue off chooses by noise-corrected sharpness (pipeline.h, spec 6.4), not raw band energy:
// frame 1 carries extra noise (its HAL profile says so), which raises its energy above frame 2's while its corrected
// energy stays below.
TEST(BlurPipeline, SharpestAllUsesCorrectedSharpness) {
    const SyntheticSpec spec = staticSpec(4);
    SyntheticBurst b = makeSyntheticBurst(spec);
    for (int f : {0, 1, 3}) blurFrameHorizontally(b, f, 3);
    // Frame 1: extra white noise of variance V, and a HAL profile that includes it.
    const double extra = 600.0;
    std::mt19937 rng(5);
    std::normal_distribution<double> gauss(0.0, std::sqrt(extra));
    const size_t frameSize = size_t(spec.width) * size_t(spec.height);
    for (size_t k = 0; k < frameSize; ++k) {
        uint16_t& v = b.input.pixels[frameSize + k];
        v = uint16_t(std::lround(std::clamp(double(v) + gauss(rng), 0.0, 1023.0)));
    }
    for (int p = 0; p < 4; ++p) (*b.input.frames[1].halNoiseProfile)[size_t(2 * p + 1)] += extra / (kSpan * kSpan);

    // The premise: energy picks frame 1, corrected picks frame 2.
    std::vector<FrameSharpness> fs(4);
    for (int n = 0; n < 4; ++n) {
        PlaneNoise noise;
        ASSERT_TRUE(noiseFor(nullptr, b.input.frames[size_t(n)], &noise).ok());
        MemoryBudget budget(size_t(1) << 30);
        ASSERT_TRUE(measureSharpness(b.input, n, noise, 1.0, budget, &fs[size_t(n)]).ok());
    }
    for (int n : {0, 2, 3}) EXPECT_GT(fs[1].energy, fs[size_t(n)].energy) << n;
    for (int n : {0, 1, 3}) EXPECT_GT(fs[2].corrected, fs[size_t(n)].corrected) << n;

    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, paramsFrom(R"({"referenceRule":"sharpestAll"})"));
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["referenceIndex"], 2);
    EXPECT_GT(r["timingsMs"]["sharpness"].get<double>(), 0.0);
}

// Ruling N4: under the auto rule with the rescue on, the reference candidates are the first 3 kept frames.
TEST(BlurPipeline, AutoRuleCandidatesFromKeptFrames) {
    const SyntheticSpec spec = staticSpec(6);
    SyntheticBurst b = makeSyntheticBurst(spec);
    for (int f : {0, 1}) blurFrameHorizontally(b, f, 9);
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, paramsFrom(R"({"blurRescue":{"enabled":true}})"));
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["referenceRule"], "first3");
    EXPECT_EQ(rejectedIndices(r), (std::vector<int>{0, 1}));
    const int ref = r["referenceIndex"].get<int>();
    EXPECT_GE(ref, 2);
    EXPECT_LE(ref, 4);
    EXPECT_EQ(r["framesMerged"], 4);
}

// The rescue skipped (flat scene: no detail above noise) merges every frame with weight 1.
TEST(BlurPipeline, SkippedOnFlatScene) {
    SyntheticSpec spec = staticSpec(5);
    spec.flat = true;
    SyntheticBurst b = makeSyntheticBurst(spec);
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, paramsFrom(kRescue));
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["blurRescue"]["applied"], false);
    EXPECT_EQ(r["blurRescue"]["skippedReason"], "scene detail below noise");
    EXPECT_EQ(r["blurRescue"]["rejectedCount"], 0);
    EXPECT_EQ(r["framesMerged"], 5);
}

// Review M2: a fractional weight reaches mergeFrames in compacted order. Frame 1 (k = 9) is rejected and frame 3 (k = 3,
// relative about 0.68) is down-weighted. Removing a rejected frame changes no other frame's relative (the maximum is a
// kept frame), so the run must equal, bit for bit, the run on the burst with frame 1 removed beforehand, where nothing
// is compacted; weights shifted by one position would merge frame 3 at weight 1 and frame 4 at its weight.
TEST(BlurPipeline, FractionalWeightInCompactedOrder) {
    const SyntheticSpec spec = staticSpec(6);
    SyntheticBurst full = blurredBeforeNoise(spec, {{1, 9}, {3, 3}});
    BurstInput pre = full.input;   // frame 1 removed before runPipeline; manifest indices kept
    for (size_t n = 0; n < pre.frames.size(); ++n) pre.frames[n].manifestIndex = int(n);
    for (size_t n = 0; n < full.input.frames.size(); ++n) full.input.frames[n].manifestIndex = int(n);
    const size_t frameSize = size_t(spec.width) * size_t(spec.height);
    pre.frames.erase(pre.frames.begin() + 1);
    pre.pixels.erase(pre.pixels.begin() + std::ptrdiff_t(frameSize), pre.pixels.begin() + std::ptrdiff_t(2 * frameSize));

    const PipelineOutput a = runPipeline(std::move(full.input), nullptr, paramsFrom(kRescue));
    const PipelineOutput b = runPipeline(std::move(pre), nullptr, paramsFrom(kRescue));
    ASSERT_TRUE(a.status.ok()) << a.status.message;
    ASSERT_TRUE(b.status.ok()) << b.status.message;
    const json ra = reportOf(a), rb = reportOf(b);
    EXPECT_EQ(rejectedIndices(ra), (std::vector<int>{1}));
    EXPECT_TRUE(rejectedIndices(rb).empty());
    const double wa = ra["blurRescue"]["frames"][3]["weight"].get<double>();
    EXPECT_GT(wa, 0.0);
    EXPECT_LT(wa, 1.0);
    EXPECT_EQ(rb["blurRescue"]["frames"][2]["index"], 3);
    EXPECT_EQ(rb["blurRescue"]["frames"][2]["weight"].get<double>(), wa);
    EXPECT_EQ(ra["referenceIndex"], rb["referenceIndex"]);
    EXPECT_EQ(ra["framesMerged"], 5);
    EXPECT_EQ(rb["framesMerged"], 5);
    EXPECT_TRUE(a.linear->pixels == b.linear->pixels);
    EXPECT_TRUE(a.finished->rgb == b.finished->rgb);
}
