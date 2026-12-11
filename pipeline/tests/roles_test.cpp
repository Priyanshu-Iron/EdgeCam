// Frame roles and shutter-nearest selection (M3 spec sections 5.1 and 6.3 steps 1, 2 and 4): the loader keeps the long
// frame, runPipeline checks base and long frames separately, keeps the base frames nearest the shutter and picks the
// reference among the 3 base frames nearest it.
#include <gtest/gtest.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "edgecam/io.h"
#include "edgecam/pipeline.h"
#include "pipeline_detail.h"
#include "synthetic.h"

using namespace edgecam;
using namespace edgecam::testing;
using nlohmann::json;

namespace {

SyntheticSpec smallSpec(int frames) {
    SyntheticSpec s;
    s.width = 128;
    s.height = 96;
    s.frames = frames;
    s.textured = true;
    return s;
}

json reportOf(const PipelineOutput& out) {
    json r = json::parse(out.reportJson, nullptr, false);
    EXPECT_FALSE(r.is_discarded()) << out.reportJson;
    return r;
}

bool contains(const std::string& s, const std::string& part) { return s.find(part) != std::string::npos; }

bool hasWarning(const json& r, const std::string& text) {
    for (const auto& w : r["warnings"])
        if (w.get<std::string>() == text) return true;
    return false;
}

ModeParams quickParams() {
    ModeParams p;
    p.produceFinished = false;
    p.produceLinear = false;
    return p;
}

// 5x5 box blur over same-colour samples (raw step 2), edges clamped to the same CFA phase; frame f of the burst, in place.
void blurFrame(BurstInput& b, int f) {
    const int w = b.width, h = b.height;
    uint16_t* px = b.pixels.data() + size_t(w) * size_t(h) * size_t(f);
    const std::vector<uint16_t> in(px, px + size_t(w) * size_t(h));
    for (int y = 0; y < h; ++y)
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
            px[size_t(y) * w + x] = uint16_t((s + 12) / 25);
        }
}

}  // namespace

TEST(Roles, AppendLongFrame) {
    SyntheticSpec spec = smallSpec(3);
    spec.noise = false;
    SyntheticBurst b = makeSyntheticBurst(spec);
    appendLongFrame(b, spec, LongFrameSpec{});
    ASSERT_EQ(b.input.frames.size(), 4u);
    const size_t frameSize = size_t(spec.width) * size_t(spec.height);
    ASSERT_EQ(b.input.pixels.size(), 4 * frameSize);
    const FrameMetadata& l = b.input.frames.back();
    EXPECT_EQ(l.role, FrameRole::kLong);
    EXPECT_EQ(l.exposureNs, spec.exposureNs * 4);
    EXPECT_GT(l.timestampNs, b.input.frames[2].timestampNs);
    EXPECT_EQ(b.input.frames[0].role, FrameRole::kBase);
    // Without noise the long frame is 4x the clean reference above black, clipped at white.
    const uint16_t* lp = b.input.pixels.data() + 3 * frameSize;
    int clipped = 0;
    for (size_t i = 0; i < frameSize; ++i) {
        const double expect = std::min(64.0 + 4.0 * b.cleanReference[i], 1023.0);
        ASSERT_NEAR(double(lp[i]), expect, 0.51) << i;
        clipped += lp[i] == 1023;
    }
    EXPECT_GT(clipped, 0);
}

TEST(Roles, LoaderKeepsLongFrame) {
    const SyntheticSpec spec = smallSpec(8);
    SyntheticBurst b = makeSyntheticBurst(spec);
    appendLongFrame(b, spec, LongFrameSpec{});
    const std::string dir = makeTempDir("roles_loader_long");
    ASSERT_TRUE(writeSyntheticFolder(b, dir).ok());
    EXPECT_TRUE(contains(readFile(dir + "/burst.json"), "\"bracketRole\": \"long\""));

    BurstInput loaded;
    const Status s = loadBurstFolder(dir, 4, &loaded);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_EQ(loaded.frames.size(), 5u);
    for (int i = 0; i < 4; ++i) {
        EXPECT_EQ(loaded.frames[size_t(i)].role, FrameRole::kBase);
        EXPECT_EQ(loaded.frames[size_t(i)].manifestIndex, i);
    }
    EXPECT_EQ(loaded.frames[4].role, FrameRole::kLong);
    EXPECT_EQ(loaded.frames[4].manifestIndex, 8);
    EXPECT_EQ(loaded.frames[4].exposureNs, spec.exposureNs * 4);
    EXPECT_EQ(loaded.framesAvailable, 8);   // base frames
    const size_t frameSize = size_t(spec.width) * size_t(spec.height);
    ASSERT_EQ(loaded.pixels.size(), 5 * frameSize);
    EXPECT_TRUE(std::equal(loaded.pixels.begin() + long(4 * frameSize), loaded.pixels.end(),
                           b.input.pixels.begin() + long(8 * frameSize)));
}

TEST(Roles, Checks) {
    const SyntheticSpec spec = smallSpec(8);

    SyntheticBurst mixed = makeSyntheticBurst(spec);
    mixed.input.frames[3].exposureNs = spec.exposureNs * 102 / 100;
    PipelineOutput out = runPipeline(std::move(mixed.input), nullptr, quickParams());
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(out.status.message, "base frames have mixed exposures")) << out.status.message;
    EXPECT_TRUE(contains(out.status.message, "(frame 3: ")) << out.status.message;

    SyntheticBurst two = makeSyntheticBurst(spec);
    appendLongFrame(two, spec, LongFrameSpec{});
    appendLongFrame(two, spec, LongFrameSpec{});
    out = runPipeline(std::move(two.input), nullptr, quickParams());
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(out.status.message, "at most one long frame")) << out.status.message;

    SyntheticBurst low = makeSyntheticBurst(spec);
    LongFrameSpec lowSpec;
    lowSpec.ratio = 1.2;
    appendLongFrame(low, spec, lowSpec);
    out = runPipeline(std::move(low.input), nullptr, quickParams());
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(out.status.message, "long frame ratio below 1.5")) << out.status.message;
    EXPECT_EQ(reportOf(out)["error"]["code"], "invalidInput");

    // A long frame does not count as a mixed exposure among the base frames; it is fused after the base merge (Task 3).
    SyntheticBurst good = makeSyntheticBurst(spec);
    appendLongFrame(good, spec, LongFrameSpec{});
    out = runPipeline(std::move(good.input), nullptr, quickParams());
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    const json r = reportOf(out);
    EXPECT_FALSE(hasWarning(r, "long frame ignored: bracketing not built")) << r["warnings"];
    EXPECT_EQ(r["bracket"]["used"], true);
    EXPECT_EQ(r["bracket"]["longIndex"], 8);
    EXPECT_EQ(r["framesUsed"], json({0, 1, 2, 3, 4, 5, 6, 7}));
    EXPECT_EQ(r["framesMerged"], 8);
    EXPECT_EQ(r["burst"]["framesAvailable"], 8);
    EXPECT_EQ(r["referenceRule"], "first3");

    // Only base frames: no long frame, no warning (M2 behaviour).
    out = runPipeline(std::move(makeSyntheticBurst(spec).input), nullptr, quickParams());
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    EXPECT_FALSE(hasWarning(reportOf(out), "long frame ignored: bracketing not built"));

    // Only a long frame: no base frame to merge.
    SyntheticBurst lone = makeSyntheticBurst(smallSpec(1));
    lone.input.frames[0].role = FrameRole::kLong;
    out = runPipeline(std::move(lone.input), nullptr, quickParams());
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(out.status.message, "base frame")) << out.status.message;

    // The M3 parameters are checked by runPipeline too.
    ModeParams badParams = quickParams();
    badParams.bracket.clipFraction = 0;
    out = runPipeline(std::move(makeSyntheticBurst(spec).input), nullptr, badParams);
    EXPECT_EQ(out.status.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(out.status.message, "bracket.clipFraction")) << out.status.message;
}

TEST(Roles, NearestShutterSelection) {
    const SyntheticSpec spec = smallSpec(10);
    ModeParams params = quickParams();
    params.maxFrames = 6;

    SyntheticBurst b = makeSyntheticBurst(spec);
    // Frames are 33.3 ms apart; the shutter is 5 ms after frame 9.
    b.input.shutterTimestampNs = b.input.frames[9].timestampNs + 5'000'000;
    PipelineOutput out = runPipeline(std::move(b.input), nullptr, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    json r = reportOf(out);
    EXPECT_EQ(r["framesUsed"], json({4, 5, 6, 7, 8, 9}));
    EXPECT_EQ(r["referenceRule"], "nearestShutter3");
    const int ref = r["referenceIndex"].get<int>();
    EXPECT_GE(ref, 7);
    EXPECT_LE(ref, 9);
    EXPECT_EQ(r["framesMerged"], 6);
    EXPECT_EQ(r["burst"]["framesAvailable"], 10);

    // A shutter between frames 2 and 3, nearer 3: frames 0 to 5 by distance (ties go to the earlier frame).
    SyntheticBurst mid = makeSyntheticBurst(spec);
    mid.input.shutterTimestampNs = (mid.input.frames[2].timestampNs + mid.input.frames[3].timestampNs) / 2;
    out = runPipeline(std::move(mid.input), nullptr, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    EXPECT_EQ(reportOf(out)["framesUsed"], json({0, 1, 2, 3, 4, 5}));

    // No shutter time: the first maxFrames (M2).
    SyntheticBurst first = makeSyntheticBurst(spec);
    out = runPipeline(std::move(first.input), nullptr, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    r = reportOf(out);
    EXPECT_EQ(r["framesUsed"], json({0, 1, 2, 3, 4, 5}));
    EXPECT_EQ(r["referenceRule"], "first3");

    // With a long frame after the base frames: it is not a base frame and is not counted against maxFrames.
    SyntheticBurst withLong = makeSyntheticBurst(spec);
    withLong.input.shutterTimestampNs = withLong.input.frames[9].timestampNs + 5'000'000;
    appendLongFrame(withLong, spec, LongFrameSpec{});
    out = runPipeline(std::move(withLong.input), nullptr, params);
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    r = reportOf(out);
    EXPECT_EQ(r["framesUsed"], json({4, 5, 6, 7, 8, 9}));
    EXPECT_EQ(r["bracket"]["used"], true);
    EXPECT_EQ(r["bracket"]["longIndex"], 10);
}

TEST(Roles, ReferenceNearestShutter) {
    SyntheticSpec spec = smallSpec(6);
    SyntheticBurst b = makeSyntheticBurst(spec);
    blurFrame(b.input, 3);
    blurFrame(b.input, 5);
    const int64_t shutter = b.input.frames[5].timestampNs;

    SyntheticBurst b2 = b;   // the same pixels, no shutter time
    b.input.shutterTimestampNs = shutter;
    PipelineOutput out = runPipeline(std::move(b.input), nullptr, quickParams());
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    json r = reportOf(out);
    EXPECT_EQ(r["referenceIndex"], 4);
    EXPECT_EQ(r["referenceRule"], "nearestShutter3");
    EXPECT_EQ(r["framesUsed"], json({0, 1, 2, 3, 4, 5}));

    out = runPipeline(std::move(b2.input), nullptr, quickParams());
    ASSERT_TRUE(out.status.ok()) << out.status.message;
    r = reportOf(out);
    EXPECT_GE(r["referenceIndex"].get<int>(), 0);
    EXPECT_LE(r["referenceIndex"].get<int>(), 2);
    EXPECT_EQ(r["referenceRule"], "first3");
}

TEST(Roles, SelectFramesMovesLongFrameOut) {
    // Base frames 1, 3, 4 of 5 kept in order in an exact buffer; the long frame (position 5) in a buffer of its own.
    SyntheticSpec spec = smallSpec(5);
    spec.width = 32;
    spec.height = 16;
    SyntheticBurst b = makeSyntheticBurst(spec);
    appendLongFrame(b, spec, LongFrameSpec{});
    const BurstInput original = b.input;
    const size_t frameSize = size_t(32) * 16;
    auto frameOf = [&](const BurstInput& in, size_t i) {
        return std::vector<uint16_t>(in.pixels.begin() + long(i * frameSize), in.pixels.begin() + long((i + 1) * frameSize));
    };
    detail::LongFrame longFrame;
    detail::selectFrames(b.input, {1, 3, 4}, 5, &longFrame);
    ASSERT_EQ(b.input.frames.size(), 3u);
    EXPECT_EQ(b.input.pixels.size(), 3 * frameSize);
    EXPECT_EQ(b.input.pixels.capacity(), 3 * frameSize);
    EXPECT_EQ(frameOf(b.input, 0), frameOf(original, 1));
    EXPECT_EQ(frameOf(b.input, 1), frameOf(original, 3));
    EXPECT_EQ(frameOf(b.input, 2), frameOf(original, 4));
    EXPECT_EQ(b.input.frames[1].timestampNs, original.frames[3].timestampNs);
    for (const FrameMetadata& m : b.input.frames) EXPECT_EQ(m.role, FrameRole::kBase);
    EXPECT_EQ(longFrame.meta.role, FrameRole::kLong);
    EXPECT_EQ(longFrame.pixels, frameOf(original, 5));

    // A prefix of base frames with the long frame last: no long frame wanted, the prefix kept.
    SyntheticBurst p = makeSyntheticBurst(spec);
    appendLongFrame(p, spec, LongFrameSpec{});
    detail::LongFrame unused;
    detail::selectFrames(p.input, {0, 1}, -1, &unused);
    EXPECT_EQ(p.input.frames.size(), 2u);
    EXPECT_EQ(p.input.pixels.capacity(), 2 * frameSize);
    EXPECT_TRUE(unused.pixels.empty());
}
