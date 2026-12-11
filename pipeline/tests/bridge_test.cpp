// The JNI-free bridge (M3 spec 5.2): prepare from memory and from a folder, run, result JSON, copies into caller
// buffers, the linear DNG, errors, reruns after a refusal (spec D20, ruling P1) and independence of jobs.
#include <gtest/gtest.h>

#include <cstdint>
#include <cstring>
#include <fstream>
#include <memory>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "bridge.h"
#include "edgecam/io.h"
#include "edgecam/params.h"
#include "edgecam/pipeline.h"
#include "synthetic.h"
#include "tiff.h"

using namespace edgecam;
using namespace edgecam::testing;
using nlohmann::json;

namespace {

// A 256x192 synthetic burst of 8 frames: its folder, burst.json text, colour JSON and a matching calibration.
struct Fixture {
    SyntheticSpec spec;
    SyntheticBurst burst;
    std::string folder, manifest, color, calDir;
    size_t frameBytes() const { return size_t(spec.width) * size_t(spec.height) * 2; }
    std::vector<const uint8_t*> frames(const std::vector<uint16_t>& pixels) const {
        std::vector<const uint8_t*> out;
        const size_t n = size_t(spec.width) * size_t(spec.height);
        for (size_t f = 0; f * n < pixels.size(); ++f) out.push_back(reinterpret_cast<const uint8_t*>(pixels.data() + f * n));
        return out;
    }
};

Fixture makeFixture(const std::string& name) {
    Fixture fx;
    fx.burst = makeSyntheticBurst(fx.spec);
    fx.folder = makeTempDir(name + "_burst");
    EXPECT_TRUE(writeSyntheticFolder(fx.burst, fx.folder).ok());
    fx.manifest = readFile(fx.folder + "/burst.json");
    BurstInput loaded;
    EXPECT_TRUE(loadBurstFolder(fx.folder, 64, &loaded).ok());
    fx.color = dngColorInfoToJson(loaded.color);
    fx.calDir = writeSyntheticCalibration(fx.spec, makeTempDir(name + "_cal"));
    return fx;
}

std::unique_ptr<bridge::Job> prepareMemory(const Fixture& fx, const std::vector<uint16_t>& pixels) {
    return bridge::prepareFromMemory(fx.manifest, fx.color, fx.frames(pixels), fx.frameBytes(), 0);
}

json resultOf(const bridge::Job& job) {
    json r = json::parse(bridge::resultJson(job), nullptr, false);
    EXPECT_FALSE(r.is_discarded()) << bridge::resultJson(job);
    return r;
}

std::vector<uint8_t> rgbaOf(const bridge::Job& job) {
    const json r = resultOf(job);
    if (!r["finished"].is_object()) return {};
    const int w = r["finished"]["width"], h = r["finished"]["height"];
    std::vector<uint8_t> out(size_t(w) * size_t(h) * 4);
    EXPECT_TRUE(bridge::copyRgba(job, out.data(), out.size(), w * 4));
    return out;
}

std::vector<uint8_t> gainMapOf(const bridge::Job& job) {
    const json r = resultOf(job);
    if (!r["gainMap"].is_object()) return {};
    const int w = r["gainMap"]["width"], h = r["gainMap"]["height"];
    std::vector<uint8_t> out(size_t(w) * size_t(h));
    EXPECT_TRUE(bridge::copyGainMap(job, out.data(), out.size(), w));
    return out;
}

std::string statusCode(const bridge::Job& job) { return resultOf(job)["status"]["code"].get<std::string>(); }
std::string statusMessage(const bridge::Job& job) { return resultOf(job)["status"]["message"].get<std::string>(); }

}  // namespace

TEST(Bridge, MemoryRuns) {
    EXPECT_EQ(bridge::version().rfind("EdgeCam pipeline ", 0), 0u) << bridge::version();
    const Fixture fx = makeFixture("bridge_memory_runs");
    auto job = prepareMemory(fx, fx.burst.input.pixels);
    ASSERT_NE(job, nullptr);
    {
        const json r = resultOf(*job);
        EXPECT_EQ(r["status"]["code"], "ok") << r.dump();
        EXPECT_TRUE(r["finished"].is_null());
        EXPECT_TRUE(r["gainMap"].is_null());
        EXPECT_TRUE(r["report"].is_null());
        EXPECT_EQ(r["linearAvailable"], false);
        EXPECT_TRUE(r["timingsMs"]["prepare"].is_number());
        const json s = json::parse(bridge::inputSummaryJson(*job));
        EXPECT_EQ(s["frames"], 8);
        EXPECT_EQ(s["longFrames"], 0);
        EXPECT_EQ(s["width"], 256);
        EXPECT_EQ(s["height"], 192);
        EXPECT_EQ(s["cfa"], "GBRG");
        EXPECT_EQ(s["color"], json::parse(fx.color));
    }
    bridge::run(*job, fx.calDir, "{}", 0);
    json r = resultOf(*job);
    ASSERT_EQ(r["status"]["code"], "ok") << r.dump();
    EXPECT_EQ(r["finished"]["width"], 240);
    EXPECT_EQ(r["finished"]["height"], 176);
    EXPECT_EQ(r["gainMap"]["width"], 60);
    EXPECT_EQ(r["gainMap"]["height"], 44);
    EXPECT_EQ(r["gainMap"]["ratioMax"], 4.0);
    EXPECT_EQ(r["gainMap"]["epsilonSdr"], 0.015625);
    EXPECT_EQ(r["rotationDegrees"], 0);
    EXPECT_TRUE(r["report"].is_object());
    EXPECT_TRUE(r["report"]["calibration"].is_object()) << r["report"].dump();
    for (const char* k : {"prepare", "pipeline", "rotate"}) EXPECT_TRUE(r["timingsMs"][k].is_number()) << k;

    std::vector<uint8_t> rgba(size_t(240) * 176 * 4);
    ASSERT_TRUE(bridge::copyRgba(*job, rgba.data(), rgba.size(), 960));
    for (size_t i = 3; i < rgba.size(); i += 4) ASSERT_EQ(rgba[i], 255) << i;
    EXPECT_FALSE(bridge::copyRgba(*job, rgba.data(), rgba.size(), 959));
    EXPECT_FALSE(bridge::copyRgba(*job, rgba.data(), rgba.size() - 1, 960));
    // A wider stride writes each row at its offset.
    std::vector<uint8_t> padded(size_t(1000) * 176, 7);
    ASSERT_TRUE(bridge::copyRgba(*job, padded.data(), padded.size(), 1000));
    EXPECT_EQ(std::memcmp(padded.data() + 1000, rgba.data() + 960, 960), 0);
    EXPECT_EQ(padded[960], 7);
    std::vector<uint8_t> map(size_t(60) * 44);
    EXPECT_TRUE(bridge::copyGainMap(*job, map.data(), map.size(), 60));
    EXPECT_FALSE(bridge::copyGainMap(*job, map.data(), map.size(), 59));

    auto rotated = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*rotated, fx.calDir, "{}", 90);
    r = resultOf(*rotated);
    ASSERT_EQ(r["status"]["code"], "ok") << r.dump();
    EXPECT_EQ(r["finished"]["width"], 176);
    EXPECT_EQ(r["finished"]["height"], 240);
    EXPECT_EQ(r["gainMap"]["width"], 44);
    EXPECT_EQ(r["gainMap"]["height"], 60);
    EXPECT_EQ(r["rotationDegrees"], 90);
}

TEST(Bridge, MemoryEqualsFolder) {
    const Fixture fx = makeFixture("bridge_memory_folder");
    const std::string params = R"({"bracket": {"enabled": false}})";
    auto mem = prepareMemory(fx, fx.burst.input.pixels);
    auto folder = bridge::prepareFromFolder(fx.folder, 0);
    ASSERT_EQ(statusCode(*folder), "ok") << statusMessage(*folder);
    bridge::run(*mem, fx.calDir, params, 90);
    bridge::run(*folder, fx.calDir, params, 90);
    ASSERT_EQ(statusCode(*mem), "ok") << statusMessage(*mem);
    ASSERT_EQ(statusCode(*folder), "ok") << statusMessage(*folder);
    const std::vector<uint8_t> a = rgbaOf(*mem), b = rgbaOf(*folder);
    ASSERT_FALSE(a.empty());
    EXPECT_TRUE(a == b);
    const std::vector<uint8_t> ga = gainMapOf(*mem), gb = gainMapOf(*folder);
    ASSERT_FALSE(ga.empty());
    EXPECT_TRUE(ga == gb);
}

TEST(Bridge, CopiesDuringPrepare) {
    const Fixture fx = makeFixture("bridge_copies");
    auto reference = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*reference, fx.calDir, "{}", 0);
    ASSERT_EQ(statusCode(*reference), "ok");

    std::vector<uint16_t> source = fx.burst.input.pixels;
    auto job = prepareMemory(fx, source);
    std::fill(source.begin(), source.end(), uint16_t(0));
    std::vector<uint16_t>().swap(source);   // and freed: the job must not read it
    bridge::run(*job, fx.calDir, "{}", 0);
    ASSERT_EQ(statusCode(*job), "ok") << statusMessage(*job);
    EXPECT_TRUE(rgbaOf(*job) == rgbaOf(*reference));
}

TEST(Bridge, Errors) {
    const Fixture fx = makeFixture("bridge_errors");
    {
        std::vector<uint8_t> small(1000, 0);
        std::vector<const uint8_t*> frames(8, small.data());
        auto job = bridge::prepareFromMemory(fx.manifest, fx.color, frames, 1000, 0);
        ASSERT_NE(job, nullptr);
        EXPECT_EQ(statusCode(*job), "invalidInput");
        const std::string msg = statusMessage(*job);
        EXPECT_NE(msg.find("frame size 1000 bytes, expected 98304"), std::string::npos) << msg;
        bridge::run(*job, fx.calDir, "{}", 0);   // does nothing
        EXPECT_EQ(statusCode(*job), "invalidInput");
        EXPECT_EQ(statusMessage(*job), msg);
        EXPECT_TRUE(resultOf(*job)["report"].is_null());
        EXPECT_FALSE(bridge::writeLinearDng(*job, makeTempDir("bridge_err_dng") + "/x.dng").empty());
        uint8_t dst[16];
        EXPECT_FALSE(bridge::copyRgba(*job, dst, sizeof dst, 4));
        EXPECT_FALSE(bridge::copyGainMap(*job, dst, sizeof dst, 4));
    }
    {   // a frame count other than the manifest's
        auto frames = fx.frames(fx.burst.input.pixels);
        frames.pop_back();
        auto job = bridge::prepareFromMemory(fx.manifest, fx.color, frames, fx.frameBytes(), 0);
        EXPECT_EQ(statusCode(*job), "invalidInput");
        EXPECT_NE(statusMessage(*job).find("7 frames"), std::string::npos) << statusMessage(*job);
    }
    {   // malformed manifest and colour
        auto a = bridge::prepareFromMemory("{", fx.color, fx.frames(fx.burst.input.pixels), fx.frameBytes(), 0);
        EXPECT_EQ(statusCode(*a), "invalidInput");
        auto b = bridge::prepareFromMemory(fx.manifest, "[]", fx.frames(fx.burst.input.pixels), fx.frameBytes(), 0);
        EXPECT_EQ(statusCode(*b), "invalidInput");
        auto c = bridge::prepareFromFolder(makeTempDir("bridge_no_burst"), 0);
        EXPECT_EQ(statusCode(*c), "invalidInput");
    }
    {   // a calibration of another sensor size
        SyntheticSpec other;
        other.width = 512;
        other.height = 384;
        const std::string otherCal = writeSyntheticCalibration(other, makeTempDir("bridge_err_cal_size"));
        auto job = prepareMemory(fx, fx.burst.input.pixels);
        EXPECT_FALSE(bridge::writeLinearDng(*job, makeTempDir("bridge_err_dng2") + "/x.dng").empty());   // before run
        bridge::run(*job, otherCal, "{}", 0);
        EXPECT_EQ(statusCode(*job), "calibrationMismatch") << statusMessage(*job);
        EXPECT_TRUE(resultOf(*job)["report"].is_object());
        EXPECT_TRUE(resultOf(*job)["finished"].is_null());
    }
    {   // calibration schema 2, and a missing calibration folder: "calibration: " prefix (P15)
        const std::string dir = writeSyntheticCalibration(fx.spec, makeTempDir("bridge_err_schema"));
        json doc = json::parse(readFile(dir + "/calibration.json"));
        doc["schemaVersion"] = 2;
        std::ofstream(dir + "/calibration.json") << doc.dump();
        auto job = prepareMemory(fx, fx.burst.input.pixels);
        bridge::run(*job, dir, "{}", 0);
        EXPECT_EQ(statusCode(*job), "unsupportedCalibrationSchema");
        EXPECT_EQ(statusMessage(*job).rfind("calibration: ", 0), 0u) << statusMessage(*job);
        bridge::run(*job, makeTempDir("bridge_err_nocal") + "/missing", "{}", 0);
        EXPECT_EQ(statusCode(*job), "invalidInput");
        EXPECT_EQ(statusMessage(*job).rfind("calibration: ", 0), 0u) << statusMessage(*job);
    }
    {   // bad params and rotation
        auto job = prepareMemory(fx, fx.burst.input.pixels);
        bridge::run(*job, fx.calDir, R"({"nope": 1})", 0);
        EXPECT_EQ(statusCode(*job), "invalidInput");
        EXPECT_NE(statusMessage(*job).find("unknown parameter nope"), std::string::npos) << statusMessage(*job);
        bridge::run(*job, fx.calDir, "{}", 45);
        EXPECT_EQ(statusCode(*job), "invalidInput");
        EXPECT_NE(statusMessage(*job).find("rotation 45"), std::string::npos) << statusMessage(*job);
    }
}

TEST(Bridge, RunAgainAfterRefusal) {
    const Fixture fx = makeFixture("bridge_rerun");
    auto reference = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*reference, fx.calDir, "{}", 0);
    ASSERT_EQ(statusCode(*reference), "ok");

    auto job = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*job, fx.calDir, R"({"memoryBudgetBytes": 1000000})", 0);
    EXPECT_EQ(statusCode(*job), "budgetExceeded") << statusMessage(*job);
    EXPECT_TRUE(resultOf(*job)["report"].is_object());
    // The refused job keeps its burst: it can run again, also uncalibrated or with fewer frames.
    SyntheticSpec other;
    other.width = 512;
    other.height = 384;
    bridge::run(*job, writeSyntheticCalibration(other, makeTempDir("bridge_rerun_othercal")), "{}", 0);
    EXPECT_EQ(statusCode(*job), "calibrationMismatch");
    const json s = json::parse(bridge::inputSummaryJson(*job));
    EXPECT_EQ(s["frames"], 8);
    bridge::run(*job, fx.calDir, "{}", 0);
    ASSERT_EQ(statusCode(*job), "ok") << statusMessage(*job);
    EXPECT_TRUE(rgbaOf(*job) == rgbaOf(*reference));

    auto uncal = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*uncal, fx.calDir, R"({"memoryBudgetBytes": 1000000})", 0);
    bridge::run(*uncal, "", R"({"maxFrames": 4})", 0);
    const json r = resultOf(*uncal);
    ASSERT_EQ(r["status"]["code"], "ok") << r.dump();
    EXPECT_EQ(r["report"]["calibration"], "none");
    EXPECT_EQ(r["report"]["framesUsed"].size(), 4u);
}

TEST(Bridge, LinearDng) {
    const Fixture fx = makeFixture("bridge_linear");
    auto job = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*job, fx.calDir, R"({"produceLinear": true})", 0);
    const json r = resultOf(*job);
    ASSERT_EQ(r["status"]["code"], "ok") << r.dump();
    EXPECT_EQ(r["linearAvailable"], true);
    const std::string path = makeTempDir("bridge_linear_dng") + "/merged.dng";
    EXPECT_EQ(bridge::writeLinearDng(*job, path), "");
    tiff::DngHeader h;
    ASSERT_TRUE(tiff::readDngHeader(path, &h).ok());
    EXPECT_EQ(h.width, 256);
    EXPECT_EQ(h.height, 192);
    EXPECT_FALSE(bridge::writeLinearDng(*job, makeTempDir("bridge_linear_bad") + "/no/such/dir/x.dng").empty());

    auto none = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*none, fx.calDir, R"({"produceLinear": false})", 0);
    ASSERT_EQ(statusCode(*none), "ok");
    EXPECT_EQ(resultOf(*none)["linearAvailable"], false);
    EXPECT_FALSE(bridge::writeLinearDng(*none, makeTempDir("bridge_linear_none") + "/x.dng").empty());
}

TEST(Bridge, Independent) {
    const Fixture fx = makeFixture("bridge_independent");
    SyntheticSpec spec2 = fx.spec;
    spec2.seed = 7;
    spec2.meanDn = 120;
    Fixture fy = fx;
    fy.spec = spec2;
    fy.burst = makeSyntheticBurst(spec2);

    auto aloneA = prepareMemory(fx, fx.burst.input.pixels);
    bridge::run(*aloneA, fx.calDir, "{}", 0);
    auto aloneB = prepareMemory(fy, fy.burst.input.pixels);
    bridge::run(*aloneB, fx.calDir, "{}", 270);

    auto a = prepareMemory(fx, fx.burst.input.pixels);
    auto b = prepareMemory(fy, fy.burst.input.pixels);
    bridge::run(*b, fx.calDir, "{}", 270);
    bridge::run(*a, fx.calDir, "{}", 0);
    ASSERT_EQ(statusCode(*a), "ok");
    ASSERT_EQ(statusCode(*b), "ok");
    const std::vector<uint8_t> ra = rgbaOf(*a), rb = rgbaOf(*b);
    EXPECT_TRUE(ra == rgbaOf(*aloneA));
    EXPECT_TRUE(rb == rgbaOf(*aloneB));
    EXPECT_FALSE(ra == rb);
    EXPECT_TRUE(gainMapOf(*a) == gainMapOf(*aloneA));
    EXPECT_TRUE(gainMapOf(*b) == gainMapOf(*aloneB));
}

// Ruling P1: the checks of runPipeline before it consumes the burst, run alone; the burst is left as it was.
TEST(CheckPipelineInput, MatchesRunPipelineWithoutConsuming) {
    SyntheticSpec spec;
    SyntheticBurst burst = makeSyntheticBurst(spec);
    for (FrameMetadata& m : burst.input.frames) m.manifestIndex = -1;   // named by position, as runPipeline does
    const std::vector<uint16_t> pixels = burst.input.pixels;
    ModeParams overBudget, badParams, plain;
    overBudget.memoryBudgetBytes = 1000000;
    badParams.bracket.minRatio = 1;   // validateModeParams refuses it
    const std::vector<ModeParams> cases = {overBudget, badParams, plain};
    for (size_t c = 0; c < cases.size(); ++c) {
        const ModeParams& params = cases[c];
        const bool expectOk = c == 2;
        std::string report;
        const Status s = checkPipelineInput(burst.input, nullptr, params, &report);
        EXPECT_TRUE(burst.input.pixels == pixels);
        EXPECT_EQ(burst.input.frames.front().manifestIndex, -1);
        BurstInput copy = burst.input;
        const PipelineOutput out = runPipeline(std::move(copy), nullptr, params);
        if (expectOk) {
            EXPECT_TRUE(s.ok()) << s.message;
            EXPECT_TRUE(out.status.ok()) << out.status.message;
            EXPECT_FALSE(json::parse(report).contains("error"));
        } else {
            EXPECT_FALSE(s.ok());
            EXPECT_EQ(s.code, out.status.code) << s.message;
            EXPECT_EQ(s.message, out.status.message);
            const json r = json::parse(report);
            EXPECT_EQ(r["error"]["message"], s.message);
        }
    }
    // A frame named in a refusal is named by its position.
    BurstInput mixed = burst.input;
    mixed.frames[3].exposureNs *= 2;
    const Status s = checkPipelineInput(mixed, nullptr, ModeParams{});
    EXPECT_NE(s.message.find("frame 3:"), std::string::npos) << s.message;
}
