// pipeline-cli exit codes and outputs (spec section 9), by spawning the binary.
#include <gtest/gtest.h>

#include <sys/wait.h>

#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <string>

#include <nlohmann/json.hpp>

#include "synthetic.h"
#include "testdata.h"

namespace fs = std::filesystem;
using edgecam::testing::makeSyntheticBurst;
using edgecam::testing::makeTempDir;
using edgecam::testing::SyntheticSpec;
using edgecam::testing::writeSyntheticCalibration;
using edgecam::testing::writeSyntheticFolder;
using nlohmann::json;

namespace {

struct Result { int code; std::string err; };

std::string slurp(const fs::path& p) {
    std::ifstream f(p, std::ios::binary);
    std::stringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

Result run(const std::string& args, const std::string& tag = "x") {
    const fs::path errFile = fs::path(makeTempDir("cli_err_" + tag)) / "stderr.txt";
    const std::string cmd = std::string("\"") + EDGECAM_CLI + "\" " + args + " 2> \"" + errFile.string() + "\" >/dev/null";
    const int st = std::system(cmd.c_str());
    return {WIFEXITED(st) ? WEXITSTATUS(st) : -1, slurp(errFile)};
}

SyntheticSpec spec512() {
    SyntheticSpec s;
    s.width = 512;
    s.height = 384;
    s.frames = 4;
    s.textured = true;
    s.shiftsRaw = {{0, 0}, {2, 0}, {-4, 2}, {6, -4}};
    return s;
}

struct Fixture {
    SyntheticSpec spec = spec512();
    std::string folder, cal, out;
    explicit Fixture(const std::string& name) {
        folder = makeTempDir("cli_burst_" + name);
        EXPECT_TRUE(writeSyntheticFolder(makeSyntheticBurst(spec), folder).ok());
        cal = writeSyntheticCalibration(spec, makeTempDir("cli_cal_" + name));
        out = (fs::path(makeTempDir("cli_out_" + name)) / "o").string();
    }
    std::string base() const { return "\"" + folder + "\" --out \"" + out + "\" "; }
};

}  // namespace

TEST(Cli, SucceedsAndWritesFourFiles) {
    Fixture f("ok");
    const Result r = run(f.base() + "--calibration \"" + f.cal + "\"", "ok");
    EXPECT_EQ(r.code, 0) << r.err;
    for (const char* n : {"merged.dng", "final.png", "final.jpg", "report.json"})
        EXPECT_TRUE(fs::exists(fs::path(f.out) / n)) << n;
    const json rep = json::parse(slurp(fs::path(f.out) / "report.json"), nullptr, false);
    ASSERT_FALSE(rep.is_discarded());
    EXPECT_TRUE(rep["timingsMs"].contains("load"));
    EXPECT_EQ(rep["framesUsed"].size(), 4u);
}

TEST(Cli, NoDngNoFinishSkipsThoseOutputs) {
    Fixture f("skip");
    EXPECT_EQ(run(f.base() + "--no-calibration --no-dng --no-finish", "skip").code, 0);
    EXPECT_FALSE(fs::exists(fs::path(f.out) / "merged.dng"));
    EXPECT_FALSE(fs::exists(fs::path(f.out) / "final.png"));
    EXPECT_TRUE(fs::exists(fs::path(f.out) / "report.json"));
}

TEST(Cli, ParamsFileAndMaxFrames) {
    Fixture f("pf");
    const fs::path pj = fs::path(makeTempDir("cli_params")) / "p.json";
    std::ofstream(pj) << R"({"merge": {"spatialStrength": 0}, "maxFrames": 3})";
    EXPECT_EQ(run(f.base() + "--calibration \"" + f.cal + "\" --params \"" + pj.string() + "\"", "pf").code, 0);
    EXPECT_EQ(json::parse(slurp(fs::path(f.out) / "report.json"))["framesUsed"].size(), 3u);
    Fixture g("mf");
    EXPECT_EQ(run(g.base() + "--calibration \"" + g.cal + "\" --max-frames 2", "mf").code, 0);
    const json rg = json::parse(slurp(fs::path(g.out) / "report.json"));
    EXPECT_EQ(rg["framesUsed"].size(), 2u);
    EXPECT_EQ(rg["burst"]["framesAvailable"], 4);   // frames in the burst, not the 2 loaded (spec 6.8)
}

// Spec 6.7: final.jpg at quality 95 by default (the output is deterministic, so the bytes match an explicit 95).
TEST(Cli, DefaultJpegQualityIs95) {
    Fixture f("q");
    ASSERT_EQ(run(f.base() + "--no-calibration --no-dng", "q").code, 0);
    const std::string dflt = slurp(fs::path(f.out) / "final.jpg");
    const std::string out95 = (fs::path(makeTempDir("cli_out_q95")) / "o").string();
    ASSERT_EQ(run("\"" + f.folder + "\" --out \"" + out95 + "\" --no-calibration --no-dng --jpeg-quality 95", "q95").code, 0);
    const std::string out94 = (fs::path(makeTempDir("cli_out_q94")) / "o").string();
    ASSERT_EQ(run("\"" + f.folder + "\" --out \"" + out94 + "\" --no-calibration --no-dng --jpeg-quality 94", "q94").code, 0);
    ASSERT_FALSE(dflt.empty());
    EXPECT_EQ(dflt, slurp(fs::path(out95) / "final.jpg"));
    EXPECT_NE(dflt, slurp(fs::path(out94) / "final.jpg"));
}

// Spec 9: a failure to write an output is "anything else", exit 1 (not 3, which is an invalid burst); report.json
// carries the error.
TEST(Cli, OutputWriteFailureIsExit1) {
    Fixture f("wfail");
    fs::create_directories(fs::path(f.out) / "merged.dng");   // a directory where the DNG must go
    const Result r = run(f.base() + "--no-calibration", "wfail");
    EXPECT_EQ(r.code, 1) << r.err;
    EXPECT_NE(r.err.find("merged.dng"), std::string::npos) << r.err;
    const json rep = json::parse(slurp(fs::path(f.out) / "report.json"), nullptr, false);
    ASSERT_FALSE(rep.is_discarded());
    EXPECT_EQ(rep["error"]["code"], "internal");
}

TEST(Cli, NoArgumentsIsUsageError) {
    const Result r = run("", "noargs");
    EXPECT_EQ(r.code, 2);
    EXPECT_NE(r.err.find("usage"), std::string::npos) << r.err;
}

TEST(Cli, NeedsCalibrationChoice) {
    Fixture f("choice");
    const Result r = run(f.base(), "choice");
    EXPECT_EQ(r.code, 2);
    EXPECT_NE(r.err.find("choose --calibration DIR or --no-calibration"), std::string::npos) << r.err;
}

TEST(Cli, UnknownOptionIsUsageError) {
    Fixture f("opt");
    EXPECT_EQ(run(f.base() + "--no-calibration --frobnicate", "opt").code, 2);
}

TEST(Cli, Schema2CalibrationIsExit4) {
    Fixture f("s2");
    const fs::path cal = fs::path(makeTempDir("cli_s2")) / "0";
    fs::copy(fs::path(edgecam::test::testdataDir()) / "calibration_v1" / "0", cal, fs::copy_options::recursive);
    json d = json::parse(slurp(cal / "calibration.json"));
    d["schemaVersion"] = 2;
    std::ofstream(cal / "calibration.json") << d.dump(2);
    const Result r = run(f.base() + "--calibration \"" + cal.string() + "\"", "s2");
    EXPECT_EQ(r.code, 4);
    EXPECT_NE(r.err.find("calibration schema 2 is not supported (expected 1)"), std::string::npos) << r.err;
    EXPECT_EQ(json::parse(slurp(fs::path(f.out) / "report.json"))["error"]["code"], "unsupportedCalibrationSchema");
}

// A calibration that cannot be loaded is refused (exit 4) and report.json names the real cause.
TEST(Cli, CalibrationLoadFailuresNameTheCause) {
    Fixture f("calmiss");
    const Result miss = run(f.base() + "--calibration \"/no/such/calibration/0\"", "calmiss");
    EXPECT_EQ(miss.code, 4) << miss.err;
    EXPECT_EQ(json::parse(slurp(fs::path(f.out) / "report.json"))["error"]["code"], "calibrationMissing");

    Fixture g("calbad");
    std::ofstream(fs::path(g.cal) / "calibration.json", std::ios::trunc) << "{ not json";
    const Result bad = run(g.base() + "--calibration \"" + g.cal + "\"", "calbad");
    EXPECT_EQ(bad.code, 4) << bad.err;
    EXPECT_EQ(json::parse(slurp(fs::path(g.out) / "report.json"))["error"]["code"], "calibrationCorrupt");
}

TEST(Cli, CalibrationForAnotherSensorIsExit4) {
    Fixture f("mm");
    const fs::path cal = fs::path(edgecam::test::testdataDir()) / "calibration_v1" / "0";
    EXPECT_EQ(run(f.base() + "--calibration \"" + cal.string() + "\"", "mm").code, 4);
}

TEST(Cli, BudgetExceededIsExit5) {
    Fixture f("bud");
    const Result r = run(f.base() + "--no-calibration --params '{\"memoryBudgetBytes\": 1000000}'", "bud");
    EXPECT_EQ(r.code, 5) << r.err;
    const json rep = json::parse(slurp(fs::path(f.out) / "report.json"));
    EXPECT_TRUE(rep.contains("error"));
    EXPECT_EQ(rep["error"]["code"], "budgetExceeded");   // the library's report: one vocabulary with the CLI's
}

TEST(Cli, MissingFolderIsExit3) {
    const std::string out = (fs::path(makeTempDir("cli_out_missing")) / "o").string();
    EXPECT_EQ(run("\"/no/such/folder\" --out \"" + out + "\" --no-calibration", "missing").code, 3);
    EXPECT_EQ(json::parse(slurp(fs::path(out) / "report.json"))["error"]["code"], "invalidInput");
}

TEST(Cli, UnknownParamFieldIsUsageErrorNamingIt) {
    Fixture f("bogus");
    const Result r = run(f.base() + "--no-calibration --params '{\"merge\": {\"bogus\": 1}}'", "bogus");
    EXPECT_EQ(r.code, 2);
    EXPECT_NE(r.err.find("merge.bogus"), std::string::npos) << r.err;
}

TEST(Cli, WrongParamTypeIsUsageError) {
    Fixture f("type");
    const Result r = run(f.base() + "--no-calibration --params '{\"maxFrames\": \"many\"}'", "type");
    EXPECT_EQ(r.code, 2);
    EXPECT_NE(r.err.find("maxFrames"), std::string::npos) << r.err;
}
