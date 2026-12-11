// runPipeline end to end on synthetic bursts (spec sections 6.1 to 6.8 and 8), the report, and the linear DNG.
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "edgecam/calibration.h"
#include "edgecam/io.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "pipeline_detail.h"
#include "synthetic.h"
#include "tiff.h"

using namespace edgecam;
using edgecam::testing::makeSyntheticBurst;
using edgecam::testing::makeTempDir;
using edgecam::testing::SyntheticBurst;
using edgecam::testing::SyntheticSpec;
using edgecam::testing::writeSyntheticCalibration;
using edgecam::testing::writeSyntheticFolder;
using nlohmann::json;

namespace {

constexpr double kSpan = 1023.0 - 64.0;   // synthetic white - black

SyntheticSpec spec512(int frames) {
    SyntheticSpec s;
    s.width = 512;
    s.height = 384;
    s.frames = frames;
    s.textured = true;
    s.shiftsRaw = {{0, 0}, {2, 0}, {-4, 2}, {6, -4}, {0, 4}, {-2, -2}, {8, 6}, {4, -6}};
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

// Metadata of a burst without its pixels (what a caller keeps for writeLinearDng; runPipeline consumes the burst).
BurstInput metadataOf(const BurstInput& b) {
    BurstInput m;
    m.cameraId = b.cameraId; m.model = b.model; m.buildFingerprint = b.buildFingerprint; m.sourceFolder = b.sourceFolder;
    m.width = b.width; m.height = b.height; m.cfa = b.cfa; m.frames = b.frames; m.color = b.color;
    return m;
}

// Raw IFD0 lookup of a little-endian classic TIFF: the bytes of tag `tag`, empty if absent.
std::vector<uint8_t> rawTag(const std::string& path, uint16_t tag) {
    std::ifstream f(path, std::ios::binary);
    std::vector<uint8_t> d((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
    auto u16 = [&](size_t o) { return uint16_t(d[o] | (d[o + 1] << 8)); };
    auto u32 = [&](size_t o) { return uint32_t(d[o]) | (uint32_t(d[o + 1]) << 8) | (uint32_t(d[o + 2]) << 16) | (uint32_t(d[o + 3]) << 24); };
    if (d.size() < 8 || d[0] != 'I' || d[1] != 'I') return {};
    const size_t ifd = u32(4);
    const int n = u16(ifd);
    for (int i = 0; i < n; ++i) {
        const size_t e = ifd + 2 + 12 * size_t(i);
        if (u16(e) != tag) continue;
        const uint32_t count = u32(e + 4);   // type 7 (UNDEFINED): one byte each
        const size_t at = count <= 4 ? e + 8 : u32(e + 8);
        return std::vector<uint8_t>(d.begin() + long(at), d.begin() + long(at + count));
    }
    return {};
}

uint32_t be32(const std::vector<uint8_t>& d, size_t o) {
    return (uint32_t(d[o]) << 24) | (uint32_t(d[o + 1]) << 16) | (uint32_t(d[o + 2]) << 8) | uint32_t(d[o + 3]);
}

double interiorRms(const std::vector<double>& err, int w, int h, int margin) {
    double sum = 0;
    size_t n = 0;
    for (int y = margin; y < h - margin; ++y)
        for (int x = margin; x < w - margin; ++x) {
            const double e = err[size_t(y) * w + x];
            sum += e * e;
            ++n;
        }
    return std::sqrt(sum / double(n));
}

}  // namespace

TEST(Pipeline, EndToEndSynthetic) {
    const SyntheticSpec spec = spec512(8);
    const Calibration cal = calibrationFor(spec, "pipeline_e2e");
    SyntheticBurst b = makeSyntheticBurst(spec);
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    ASSERT_TRUE(out.finished.has_value());
    EXPECT_EQ(out.finished->width, 512 - 16);
    EXPECT_EQ(out.finished->height, 384 - 16);
    EXPECT_EQ(out.finished->rgb.size(), size_t(496) * 368 * 3);
    ASSERT_TRUE(out.linear.has_value());
    EXPECT_EQ(out.linear->width, 512);
    EXPECT_EQ(out.linear->height, 384);
    EXPECT_EQ(out.linear->pixels.size(), size_t(512) * 384);
    EXPECT_FALSE(out.linear->appliedShading.has_value());

    const json r = reportOf(out);
    ASSERT_TRUE(r["framesUsed"].is_array());
    EXPECT_EQ(r["framesUsed"], json::array({0, 1, 2, 3, 4, 5, 6, 7}));
    EXPECT_EQ(r["framesMerged"], 8);
    ASSERT_TRUE(r["referenceIndex"].is_number_integer());
    EXPECT_GE(r["referenceIndex"].get<int>(), 0);
    EXPECT_LE(r["referenceIndex"].get<int>(), 2);
    ASSERT_EQ(r["alignment"].size(), 7u);
    for (const json& a : r["alignment"]) {
        EXPECT_GE(a["medianResidualRatio"].get<double>(), 0.7) << a.dump();
        EXPECT_LE(a["medianResidualRatio"].get<double>(), 1.5) << a.dump();
        EXPECT_TRUE(a["p90ResidualRatio"].is_number());
        EXPECT_TRUE(a["meanOffsetPx"].is_number());
        EXPECT_TRUE(a["maxOffsetPx"].is_number());
        EXPECT_TRUE(a["frameIndex"].is_number_integer());
    }
    EXPECT_EQ(r["noiseModel"]["source"], "calibration");
    EXPECT_EQ(r["noiseModel"]["isoUsed"], spec.iso);
    EXPECT_EQ(r["noiseModel"]["clamped"], false);
    for (const char* k : {"hotPixels", "reference", "align", "merge", "finishLinear", "toneMap", "finishOutput", "total"})
        EXPECT_TRUE(r["timingsMs"][k].is_number()) << k;
    EXPECT_GT(r["timingsMs"]["total"].get<double>(), 0.0);
    ASSERT_TRUE(r["trackedPeakBytes"].is_number_unsigned());
    EXPECT_GT(r["trackedPeakBytes"].get<size_t>(), 0u);
    EXPECT_EQ(r["estimatedPeakBytes"].get<size_t>(), estimatePeakBytes(512, 384, 8, ModeParams{}));
    EXPECT_LE(r["trackedPeakBytes"].get<size_t>(), r["estimatedPeakBytes"].get<size_t>());

    // The other spec 6.8 keys.
    EXPECT_TRUE(r["pipelineVersion"].is_string());
    EXPECT_EQ(r["burst"]["cameraId"], "0");
    EXPECT_EQ(r["burst"]["model"], "synthetic");
    EXPECT_EQ(r["burst"]["framesAvailable"], 8);
    EXPECT_EQ(r["burst"]["framesUsed"], r["framesUsed"]);
    EXPECT_EQ(r["burst"]["iso"], spec.iso);
    EXPECT_EQ(r["burst"]["exposureNs"], spec.exposureNs);
    EXPECT_EQ(r["calibration"]["source"], "calibration-run");
    EXPECT_EQ(r["calibration"]["schemaVersion"], 1);
    EXPECT_TRUE(r["calibration"]["createdAt"].is_string());
    EXPECT_TRUE(r["calibration"]["warnings"].is_array());
    EXPECT_EQ(r["hotPixels"]["corrected"], 0);
    EXPECT_EQ(r["shading"]["applied"], false);
    EXPECT_EQ(r["shading"]["reason"], "shading skipped");
    EXPECT_EQ(r["colour"]["matrixSource"], "colorTransform");
    EXPECT_EQ(r["colour"]["whiteBalanceGains"].size(), 4u);
    EXPECT_TRUE(r["brightnessGain"].is_number());
    EXPECT_EQ(r["ignored"], json::array({"shading_NN.bin HAL maps: scene-dependent", "DNG OpcodeList3 warp", "orientation"}));
    EXPECT_TRUE(r["warnings"].is_array());
    EXPECT_FALSE(r.contains("error"));
}

TEST(Pipeline, MergedBeatsSingleFrame) {
    SyntheticSpec spec = spec512(8);
    // The first three frames (the reference candidates) are unshifted, so the merge reproduces clean frame 0.
    spec.shiftsRaw = {{0, 0}, {0, 0}, {0, 0}, {6, -4}, {0, 4}, {-2, -2}, {8, 6}, {4, -6}};
    const Calibration cal = calibrationFor(spec, "pipeline_beats");
    SyntheticBurst b = makeSyntheticBurst(spec);
    const std::vector<uint16_t> frame0(b.input.pixels.begin(), b.input.pixels.begin() + 512 * 384);
    const std::vector<float> clean = b.cleanReference;
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    ASSERT_TRUE(out.linear.has_value());
    std::vector<double> mergedErr(clean.size()), singleErr(clean.size());
    for (size_t i = 0; i < clean.size(); ++i) {
        mergedErr[i] = out.linear->pixels[i] / 65535.0 * kSpan - clean[i];
        singleErr[i] = (double(frame0[i]) - 64.0) - clean[i];
    }
    const double merged = interiorRms(mergedErr, 512, 384, 16), single = interiorRms(singleErr, 512, 384, 16);
    EXPECT_LT(merged, 0.6 * single) << "merged " << merged << " single " << single;
}

TEST(Pipeline, Deterministic) {
    const SyntheticSpec spec = spec512(4);
    const Calibration cal = calibrationFor(spec, "pipeline_det");
    SyntheticBurst b1 = makeSyntheticBurst(spec), b2 = makeSyntheticBurst(spec);
    const PipelineOutput o1 = runPipeline(std::move(b1.input), &cal, ModeParams{});
    const PipelineOutput o2 = runPipeline(std::move(b2.input), &cal, ModeParams{});
    ASSERT_TRUE(o1.status.ok() && o2.status.ok());
    EXPECT_TRUE(o1.linear->pixels == o2.linear->pixels);
    EXPECT_TRUE(o1.finished->rgb == o2.finished->rgb);
}

TEST(Pipeline, OneFrame) {
    const SyntheticSpec spec = spec512(1);
    const Calibration cal = calibrationFor(spec, "pipeline_one");
    SyntheticBurst b = makeSyntheticBurst(spec);
    const std::vector<uint16_t> frame0 = b.input.pixels;
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["framesMerged"], 1);
    EXPECT_EQ(r["referenceIndex"], 0);
    EXPECT_EQ(r["framesUsed"], json::array({0}));
    EXPECT_TRUE(r["alignment"].is_array());
    EXPECT_TRUE(r["alignment"].empty());
    ASSERT_TRUE(out.linear.has_value());
    for (size_t i = 0; i < frame0.size(); ++i) {   // the frame itself, black removed, normalised
        const double expected = std::clamp((double(frame0[i]) - 64.0) / kSpan, 0.0, 1.0) * 65535.0;
        ASSERT_LE(std::fabs(out.linear->pixels[i] - expected), 0.5 + 1e-6) << i;
    }
    EXPECT_TRUE(out.finished.has_value());
}

TEST(Pipeline, MixedExposure) {
    const SyntheticSpec spec = spec512(8);
    const Calibration cal = calibrationFor(spec, "pipeline_mixed");
    SyntheticBurst b = makeSyntheticBurst(spec);
    b.input.frames[3].exposureNs = b.input.frames[3].exposureNs * 102 / 100;
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_NE(out.status.message.find("base frames have mixed exposures (frame 3: "), std::string::npos) << out.status.message;
    EXPECT_FALSE(out.linear.has_value());
    EXPECT_FALSE(out.finished.has_value());
    const json r = reportOf(out);
    EXPECT_EQ(r["error"]["code"], "invalidInput");
    EXPECT_EQ(r["error"]["message"], out.status.message);

    // ISO 2 % higher on one frame is refused the same way; 0.5 % is accepted by the check.
    SyntheticBurst b2 = makeSyntheticBurst(spec);
    b2.input.frames[5].iso = spec.iso * 102 / 100;
    EXPECT_EQ(runPipeline(std::move(b2.input), &cal, ModeParams{}).status.code, StatusCode::kInvalidInput);
}

TEST(Pipeline, CalibrationMismatch) {
    SyntheticSpec small = spec512(8);
    small.width = 64;
    small.height = 48;
    const Calibration cal = calibrationFor(small, "pipeline_mismatch");
    SyntheticBurst b = makeSyntheticBurst(spec512(8));
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    EXPECT_EQ(out.status.code, StatusCode::kCalibrationMismatch) << out.status.message;
    EXPECT_FALSE(out.linear.has_value());
    EXPECT_FALSE(out.finished.has_value());
    EXPECT_EQ(reportOf(out)["error"]["code"], "calibrationMismatch");

    // The identity check covers the CFA (finishLinear relies on it): same size, other CFA.
    SyntheticSpec rggb = spec512(8);
    rggb.cfa = Cfa::kRGGB;
    const Calibration calRggb = calibrationFor(rggb, "pipeline_mismatch_cfa");
    SyntheticBurst g = makeSyntheticBurst(spec512(8));   // GBRG
    const PipelineOutput outCfa = runPipeline(std::move(g.input), &calRggb, ModeParams{});
    EXPECT_EQ(outCfa.status.code, StatusCode::kCalibrationMismatch);
    EXPECT_NE(outCfa.status.message.find("cfa"), std::string::npos) << outCfa.status.message;

    // A schema the pipeline does not know is refused, never guessed.
    Calibration schema2 = calibrationFor(spec512(8), "pipeline_schema2");
    schema2.schemaVersion = 2;
    SyntheticBurst s2 = makeSyntheticBurst(spec512(8));
    EXPECT_EQ(runPipeline(std::move(s2.input), &schema2, ModeParams{}).status.code, StatusCode::kUnsupportedCalibrationSchema);
}

TEST(Pipeline, Uncalibrated) {
    SyntheticBurst b = makeSyntheticBurst(spec512(4));
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["noiseModel"]["source"], "hal-noise-profile (uncalibrated)");
    EXPECT_EQ(r["hotPixels"], "no calibration");
    EXPECT_EQ(r["shading"]["applied"], false);
    EXPECT_EQ(r["shading"]["reason"], "no calibration");
    EXPECT_EQ(r["calibration"], "none");
    EXPECT_EQ(r["alignment"].size(), 3u);

    SyntheticBurst noHal = makeSyntheticBurst(spec512(4));
    for (FrameMetadata& m : noHal.input.frames) m.halNoiseProfile.reset();
    const PipelineOutput refused = runPipeline(std::move(noHal.input), nullptr, ModeParams{});
    EXPECT_EQ(refused.status.code, StatusCode::kInvalidInput);
    EXPECT_NE(refused.status.message.find("no calibration and no HAL noise profile"), std::string::npos) << refused.status.message;
    EXPECT_FALSE(refused.linear.has_value());
    EXPECT_FALSE(refused.finished.has_value());
}

TEST(Pipeline, BudgetRefusal) {
    // The numbers the refusal is checked against, pinned at 512x384 (spec section 8):
    // A(N) = 2NP + 2 x 2 (P/4 + P/16 + P/256 + P/4096) + N x 33 x 25 x 8 + 4P = 399,816 N + 1,035,456;
    // B = 20P + 16P x 4/3 + 3 x 496 x 368 + 2P = 9,067,264. With 9,500,000 bytes, N = 21 fits and 22 does not.
    ModeParams params;
    params.maxFrames = 30;
    params.memoryBudgetBytes = 9'500'000;
    params.gainMap.enabled = false;   // M2's stage B (M3 adds 124 x 92 bytes of gain map: Memory.StageBWithGainMap)
    for (int n : {1, 21, 22, 30}) EXPECT_EQ(estimateStageABytes(512, 384, n), size_t(399'816) * n + 1'035'456) << n;
    EXPECT_EQ(estimateStageBBytes(512, 384, params), 9'067'264u);
    EXPECT_EQ(estimatePeakBytes(512, 384, 30, params), 13'029'936u);
    EXPECT_EQ(maxFramesWithinBudget(512, 384, params), 21);

    SyntheticSpec spec = spec512(30);
    spec.noise = false;
    const Calibration cal = calibrationFor(spec, "pipeline_budget");
    SyntheticBurst b = makeSyntheticBurst(spec);
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, params);
    EXPECT_EQ(out.status.code, StatusCode::kBudgetExceeded);
    EXPECT_NE(out.status.message.find("13029936"), std::string::npos) << out.status.message;
    EXPECT_NE(out.status.message.find("9500000"), std::string::npos) << out.status.message;
    EXPECT_NE(out.status.message.find("at most 21 frames"), std::string::npos) << out.status.message;
    EXPECT_FALSE(out.linear.has_value());
    EXPECT_FALSE(out.finished.has_value());
    const json r = reportOf(out);
    EXPECT_EQ(r["error"]["code"], "budgetExceeded");
    EXPECT_EQ(r["estimatedPeakBytes"], 13'029'936u);
    EXPECT_EQ(r["trackedPeakBytes"], 0u);   // refused before any work

    // Stage B alone over the budget: at most 0 frames.
    ModeParams tiny = params;
    tiny.memoryBudgetBytes = 9'000'000;
    SyntheticBurst b0 = makeSyntheticBurst(spec);
    const PipelineOutput out0 = runPipeline(std::move(b0.input), &cal, tiny);
    EXPECT_EQ(out0.status.code, StatusCode::kBudgetExceeded);
    EXPECT_NE(out0.status.message.find("at most 0 frames"), std::string::npos) << out0.status.message;

    // The same budget with maxFrames 15 uses the first 15 frames and runs. The 15 dropped frames are freed at once, so
    // the tracked bytes are those of 15 frames: within the 15-frame estimate (stage B, 9,067,264), below what the 30
    // given frames alone take (30 x 2 x 196,608 = 11,796,480).
    ModeParams fifteen = params;
    fifteen.maxFrames = 15;
    SyntheticBurst b15 = makeSyntheticBurst(spec);
    const PipelineOutput out15 = runPipeline(std::move(b15.input), &cal, fifteen);
    ASSERT_TRUE(out15.status.ok()) << out15.status.message;
    const json r15 = reportOf(out15);
    EXPECT_EQ(r15["framesUsed"].size(), 15u);
    EXPECT_EQ(r15["burst"]["framesAvailable"], 30);

    // A loader that kept only the first frames records how many the burst had; the report gives that number.
    SyntheticBurst bl = makeSyntheticBurst(spec);
    detail::keepFirstFrames(bl.input, 15);
    bl.input.framesAvailable = 30;
    const PipelineOutput outl = runPipeline(std::move(bl.input), &cal, fifteen);
    ASSERT_TRUE(outl.status.ok()) << outl.status.message;
    EXPECT_EQ(reportOf(outl)["burst"]["framesAvailable"], 30);
    EXPECT_EQ(r15["estimatedPeakBytes"], estimatePeakBytes(512, 384, 15, params));
    EXPECT_LE(r15["trackedPeakBytes"].get<size_t>(), estimatePeakBytes(512, 384, 15, params));
    EXPECT_LT(r15["trackedPeakBytes"].get<size_t>(), size_t(30) * 512 * 384 * 2);
}

TEST(Pipeline, DroppedFramesAreFreed) {
    // runPipeline's trim: the used frames end up in an exactly-sized buffer, the rest is gone.
    SyntheticSpec spec = spec512(6);
    spec.noise = false;
    SyntheticBurst b = makeSyntheticBurst(spec);
    const size_t frameSize = size_t(512) * 384;
    const std::vector<uint16_t> firstFour(b.input.pixels.begin(), b.input.pixels.begin() + long(4 * frameSize));
    detail::keepFirstFrames(b.input, 4);
    EXPECT_EQ(b.input.frames.size(), 4u);
    EXPECT_EQ(b.input.pixels.size(), 4 * frameSize);
    EXPECT_EQ(b.input.pixels.capacity(), 4 * frameSize);
    EXPECT_TRUE(b.input.pixels == firstFour);

    // A buffer with spare capacity is also made exact.
    b.input.pixels.reserve(5 * frameSize);
    detail::keepFirstFrames(b.input, 4);
    EXPECT_EQ(b.input.pixels.capacity(), 4 * frameSize);
    EXPECT_TRUE(b.input.pixels == firstFour);
}

TEST(Pipeline, ReportIndexesManifestFrames) {
    // burst.json lists 8 frames; frame 0 is incomplete and frame 2 dropped, so the loader selects entries 1, 3, 4, 5, 6, 7.
    SyntheticSpec spec = spec512(8);
    const Calibration cal = calibrationFor(spec, "pipeline_manifest_cal");
    const std::string folder = makeTempDir("pipeline_manifest");
    ASSERT_TRUE(writeSyntheticFolder(makeSyntheticBurst(spec), folder).ok());
    json doc;
    {
        std::ifstream in(folder + "/burst.json");
        doc = json::parse(in);
    }
    doc["frames"][0]["complete"] = false;
    doc["frames"][2]["dropped"] = true;
    {
        std::ofstream o(folder + "/burst.json");
        o << doc.dump(2);
    }
    BurstInput burst;
    const Status ls = loadBurstFolder(folder, 15, &burst);
    ASSERT_TRUE(ls.ok()) << ls.message;
    ASSERT_EQ(burst.frames.size(), 6u);
    const std::vector<int> expected = {1, 3, 4, 5, 6, 7};
    for (size_t i = 0; i < expected.size(); ++i) EXPECT_EQ(burst.frames[i].manifestIndex, expected[i]);

    const PipelineOutput out = runPipeline(std::move(burst), &cal, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["framesUsed"], json(expected));
    EXPECT_EQ(r["burst"]["framesUsed"], json(expected));
    const int ref = r["referenceIndex"].get<int>();
    EXPECT_TRUE(ref == 1 || ref == 3 || ref == 4) << ref;   // one of the first three selected frames
    std::vector<int> aligned;
    for (const json& a : r["alignment"]) aligned.push_back(a["frameIndex"].get<int>());
    std::vector<int> others;
    for (int i : expected)
        if (i != ref) others.push_back(i);
    EXPECT_EQ(aligned, others);

    // maxFrames 3 on the same folder: the first three selected entries.
    BurstInput b3;
    ASSERT_TRUE(loadBurstFolder(folder, 15, &b3).ok());
    ModeParams p3;
    p3.maxFrames = 3;
    const json r3 = reportOf(runPipeline(std::move(b3), &cal, p3));
    EXPECT_EQ(r3["framesUsed"], json::array({1, 3, 4}));
}

TEST(Pipeline, TrackedPeakWithinEstimateWhenStageADominates) {
    // 30 frames at 512x384: stage A (13,029,936) is above stage B (9,067,264), so the frames, pyramids, alignment
    // records, alignment temporaries and merge offsets are what the estimate has to cover.
    ModeParams params;
    params.maxFrames = 30;
    SyntheticSpec spec = spec512(30);
    spec.noise = false;
    const Calibration cal = calibrationFor(spec, "pipeline_peak");
    SyntheticBurst b = makeSyntheticBurst(spec);
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    const size_t tracked = r["trackedPeakBytes"].get<size_t>();
    EXPECT_EQ(r["estimatedPeakBytes"].get<size_t>(), 13'029'936u);
    EXPECT_LE(tracked, 13'029'936u);
    EXPECT_GE(double(tracked), 0.95 * 13'029'936);                // and the estimate is tight, not just an upper bound
    EXPECT_GT(tracked, estimateStageBBytes(512, 384, params));   // stage A was really the peak
}

TEST(Pipeline, ShadingAppliedAndInDng) {
    const SyntheticSpec spec = spec512(4);
    Calibration cal = calibrationFor(spec, "pipeline_shading");
    // Measured, raw not shaded: a radial gain map on a 9x7 corner-aligned grid, the same for every CFA position.
    const int gw = 9, gh = 7;
    auto gainAt = [](double nx, double ny) {   // nx, ny in [0, 1] across the image
        const double dx = nx - 0.5, dy = ny - 0.5;
        return 1.0 + 1.6 * (dx * dx + dy * dy);   // 1 at the centre, 1.8 in the corners
    };
    cal.shading.status = "measured";
    cal.shading.rawShadingApplied = false;
    cal.shading.gridWidth = gw;
    cal.shading.gridHeight = gh;
    cal.shading.gains.assign(size_t(gw) * gh * 4, 1.f);
    for (int gy = 0; gy < gh; ++gy)
        for (int gx = 0; gx < gw; ++gx)
            for (int p = 0; p < 4; ++p)
                cal.shading.gains[(size_t(gy) * gw + gx) * 4 + p] = float(gainAt(gx / double(gw - 1), gy / double(gh - 1)));

    // Vignetted scene: signal above black divided by the gain.
    SyntheticBurst b = makeSyntheticBurst(spec);
    for (int f = 0; f < spec.frames; ++f)
        for (int y = 0; y < spec.height; ++y)
            for (int x = 0; x < spec.width; ++x) {
                uint16_t& v = b.input.pixels[(size_t(f) * spec.height + y) * spec.width + x];
                const double g = gainAt(x / double(spec.width - 1), y / double(spec.height - 1));
                v = uint16_t(std::lround(64.0 + (double(v) - 64.0) / g));
            }
    const BurstInput meta = metadataOf(b.input);
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_EQ(r["shading"]["applied"], true);
    EXPECT_EQ(r["shading"]["reason"], "raw not shaded: gain map applied");
    ASSERT_TRUE(out.linear.has_value());
    ASSERT_TRUE(out.linear->appliedShading.has_value());
    EXPECT_EQ(out.linear->appliedShading->gridWidth, gw);

    // The linear output is the unshaded merge: still vignetted (corners about 1 / 1.8 of the centre).
    auto meanAt = [&](int x0, int y0) {
        double s = 0;
        for (int y = y0; y < y0 + 32; ++y)
            for (int x = x0; x < x0 + 32; ++x) s += out.linear->pixels[size_t(y) * 512 + x];
        return s / 1024.0;
    };
    const double centre = meanAt(240, 176), corners = (meanAt(0, 0) + meanAt(480, 0) + meanAt(0, 352) + meanAt(480, 352)) / 4;
    EXPECT_LT(corners / centre, 0.8) << corners << " " << centre;

    const std::string dir = makeTempDir("pipeline_dng");
    const std::string path = dir + "/merged.dng";
    const int ref = r["referenceIndex"].get<int>();
    const Status ws = writeLinearDng(path, meta, meta.frames[size_t(ref)], *out.linear);
    ASSERT_TRUE(ws.ok()) << ws.message;

    tiff::DngHeader h;
    ASSERT_TRUE(tiff::readDngHeader(path, &h).ok());
    EXPECT_EQ(h.width, 512);
    EXPECT_EQ(h.height, 384);
    EXPECT_EQ(h.bitsPerSample, 16);
    EXPECT_EQ(tiff::cfaFromPattern(h.cfaPattern), Cfa::kGBRG);
    EXPECT_EQ(h.whiteLevel, 65535);
    for (double bl : h.blackLevel) EXPECT_EQ(bl, 0.0);
    EXPECT_EQ(h.color.defaultCropSize, (std::array<int, 2>{496, 368}));
    std::vector<uint16_t> px(size_t(512) * 384);
    ASSERT_TRUE(tiff::readDngPixels(path, h, px.data()).ok());
    EXPECT_TRUE(px == out.linear->pixels);

    // OpcodeList2 (51009): four GainMap opcodes (ID 9), Top/Left = CFA position row/column, the calibration grid.
    const std::vector<uint8_t> op = rawTag(path, 51009);
    ASSERT_FALSE(op.empty());
    ASSERT_EQ(be32(op, 0), 4u);
    const size_t opSize = 16 + 76 + 4 * size_t(gw) * gh;
    ASSERT_EQ(op.size(), 4 + 4 * opSize);
    for (int p = 0; p < 4; ++p) {
        const size_t o = 4 + size_t(p) * opSize;
        auto beDouble = [&](size_t at) {
            const uint64_t bits = (uint64_t(be32(op, at)) << 32) | be32(op, at + 4);
            double v = 0;
            std::memcpy(&v, &bits, 8);
            return v;
        };
        EXPECT_EQ(be32(op, o), 9u);
        EXPECT_EQ(be32(op, o + 12), uint32_t(76 + 4 * gw * gh));   // parameter size
        EXPECT_EQ(be32(op, o + 16), uint32_t(p / 2));    // Top
        EXPECT_EQ(be32(op, o + 20), uint32_t(p % 2));    // Left
        EXPECT_EQ(be32(op, o + 24), 384u);               // Bottom
        EXPECT_EQ(be32(op, o + 28), 512u);               // Right
        EXPECT_EQ(be32(op, o + 32), 0u);                 // Plane
        EXPECT_EQ(be32(op, o + 36), 1u);                 // Planes
        EXPECT_EQ(be32(op, o + 40), 2u);                 // RowPitch
        EXPECT_EQ(be32(op, o + 44), 2u);                 // ColPitch
        EXPECT_EQ(be32(op, o + 48), uint32_t(gh));       // MapPointsV
        EXPECT_EQ(be32(op, o + 52), uint32_t(gw));       // MapPointsH
        EXPECT_DOUBLE_EQ(beDouble(o + 56), 1.0 / (gh - 1));   // MapSpacingV
        EXPECT_DOUBLE_EQ(beDouble(o + 64), 1.0 / (gw - 1));   // MapSpacingH
        EXPECT_EQ(beDouble(o + 72), 0.0);                // MapOriginV
        EXPECT_EQ(beDouble(o + 80), 0.0);                // MapOriginH
        EXPECT_EQ(be32(op, o + 88), 1u);                 // MapPlanes
        const uint32_t cornerBits = be32(op, o + 92);
        float corner = 0;
        std::memcpy(&corner, &cornerBits, 4);
        EXPECT_FLOAT_EQ(corner, cal.shading.gains[size_t(p)]);
    }
    // Without the finish the gain map was not applied, so the linear output does not carry it.
    ModeParams linearOnly;
    linearOnly.produceFinished = false;
    SyntheticBurst lb = makeSyntheticBurst(spec);
    const PipelineOutput lo = runPipeline(std::move(lb.input), &cal, linearOnly);
    ASSERT_TRUE(lo.status.ok()) << lo.status.message;
    ASSERT_TRUE(lo.linear.has_value());
    EXPECT_FALSE(lo.linear->appliedShading.has_value());
    // ... and the report says so (review focus 5): no gain was applied because the finish did not run.
    const json lr = reportOf(lo);
    EXPECT_EQ(lr["shading"]["applied"], false);
    EXPECT_EQ(lr["shading"]["reason"], "finish not run");

    // shadingStrength is checked up front, also when the finish does not run.
    for (double bad : {std::nan(""), -0.5}) {
        ModeParams p = linearOnly;
        p.finish.shadingStrength = bad;
        SyntheticBurst sb = makeSyntheticBurst(spec);
        const PipelineOutput so = runPipeline(std::move(sb.input), &cal, p);
        EXPECT_EQ(so.status.code, StatusCode::kInvalidInput) << bad;
        EXPECT_NE(so.status.message.find("shadingStrength"), std::string::npos);
        EXPECT_FALSE(so.linear.has_value());
    }

    // No shading: no OpcodeList2.
    LinearOutput plain = *out.linear;
    plain.appliedShading.reset();
    ASSERT_TRUE(writeLinearDng(dir + "/plain.dng", meta, meta.frames[size_t(ref)], plain).ok());
    EXPECT_TRUE(rawTag(dir + "/plain.dng", 51009).empty());
}

TEST(Pipeline, NoOutputsRequested) {
    ModeParams params;
    params.produceLinear = false;
    params.produceFinished = false;
    SyntheticBurst b = makeSyntheticBurst(spec512(3));
    const PipelineOutput out = runPipeline(std::move(b.input), nullptr, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    EXPECT_FALSE(out.linear.has_value());
    EXPECT_FALSE(out.finished.has_value());
    EXPECT_EQ(reportOf(out)["framesMerged"], 3);
}

TEST(Pipeline, RefusesMalformedInput) {
    SyntheticBurst b = makeSyntheticBurst(spec512(2));
    b.input.pixels.pop_back();
    EXPECT_EQ(runPipeline(std::move(b.input), nullptr, ModeParams{}).status.code, StatusCode::kInvalidInput);
    BurstInput empty;
    const PipelineOutput out = runPipeline(std::move(empty), nullptr, ModeParams{});
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_NE(out.status.message.find("no complete frames"), std::string::npos);
    EXPECT_EQ(reportOf(out)["error"]["code"], "invalidInput");
}

// Full-size timing (spec section 8 sizes); run with --gtest_also_run_disabled_tests.
TEST(Pipeline, DISABLED_FullSizeTiming) {
    SyntheticSpec spec;
    spec.width = 4096;
    spec.height = 3072;
    spec.frames = 8;
    spec.shiftsRaw = {{0, 0}, {2, 0}, {-4, 2}, {6, -4}, {0, 4}, {-2, -2}, {8, 6}, {4, -6}};
    const Calibration cal = calibrationFor(spec, "pipeline_full");
    SyntheticBurst b = makeSyntheticBurst(spec);
    const auto t0 = std::chrono::steady_clock::now();
    const PipelineOutput out = runPipeline(std::move(b.input), &cal, ModeParams{});
    const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    std::printf("4096x3072x8: %.0f ms; timingsMs %s; tracked %zu of estimated %zu bytes\n", ms, r["timingsMs"].dump().c_str(),
                r["trackedPeakBytes"].get<size_t>(), r["estimatedPeakBytes"].get<size_t>());
    EXPECT_LE(r["trackedPeakBytes"].get<size_t>(), r["estimatedPeakBytes"].get<size_t>());
}
