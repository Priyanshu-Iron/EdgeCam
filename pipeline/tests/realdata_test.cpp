// Real bursts through pipeline-cli. Skipped without $EDGECAM_DATA and the provisional calibration store.
#include <gtest/gtest.h>

#include <sys/wait.h>

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

namespace fs = std::filesystem;
using nlohmann::json;

namespace {

fs::path dataDir() {
    const char* e = std::getenv("EDGECAM_DATA");
    return (e != nullptr && e[0] != '\0') ? fs::path(e) : fs::path();
}
fs::path calDir() {
    const fs::path d = dataDir();
    if (d.empty()) return {};
    for (const char* p : {"calibration/store/0", "calibration/provisional/0"})
        if (fs::exists(d / p / "calibration.json")) return d / p;
    return {};
}
fs::path burstDir(const char* name) { return dataDir() / "bursts" / name; }

json readJson(const fs::path& p) {
    std::ifstream f(p);
    return json::parse(f, nullptr, false);
}

// 8-bit PNG width and height from the IHDR chunk.
std::pair<uint32_t, uint32_t> pngSize(const fs::path& p) {
    std::ifstream f(p, std::ios::binary);
    unsigned char h[24] = {};
    f.read(reinterpret_cast<char*>(h), 24);
    auto be = [&](int o) { return (uint32_t(h[o]) << 24) | (uint32_t(h[o + 1]) << 16) | (uint32_t(h[o + 2]) << 8) | h[o + 3]; };
    return {be(16), be(20)};
}

class RealDataCli : public ::testing::Test {
protected:
    void SetUp() override {
        if (dataDir().empty() || calDir().empty()) GTEST_SKIP() << "EDGECAM_DATA or the calibration store is missing";
    }
    // Returns the exit code; output goes to a per-test folder under $EDGECAM_DATA/pipeline-out.
    int runCli(const char* burst, const std::string& extra, fs::path* out) {
        if (!fs::exists(burstDir(burst))) {
            ADD_FAILURE() << "burst missing: " << burst;
            return -1;
        }
        *out = dataDir() / "pipeline-out" / (std::string("gtest_") + ::testing::UnitTest::GetInstance()->current_test_info()->name());
        std::error_code ec;
        fs::remove_all(*out, ec);
        const std::string cmd = std::string("\"") + EDGECAM_CLI + "\" \"" + burstDir(burst).string() + "\" --out \"" + out->string() +
                                "\" " + extra + " >/dev/null";
        const int st = std::system(cmd.c_str());
        return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
    }
};

}  // namespace

TEST_F(RealDataCli, NightBurst) {
    fs::path out;
    ASSERT_EQ(runCli("2026-12-11_21-59-36", "--calibration \"" + calDir().string() + "\" --max-frames 15", &out), 0);
    EXPECT_EQ(pngSize(out / "final.png"), (std::pair<uint32_t, uint32_t>{4080, 3056}));
    const json rep = readJson(out / "report.json");
    ASSERT_FALSE(rep.is_discarded());
    EXPECT_EQ(rep["framesUsed"].size(), 15u);
    EXPECT_EQ(rep["noiseModel"]["source"], "calibration");
    const json cal = readJson(calDir() / "calibration.json");
    const bool rawApplied = cal["shading"]["rawShadingApplied"].get<bool>();
    EXPECT_EQ(rep["shading"]["applied"].get<bool>(), !rawApplied) << "applied should be the opposite of rawShadingApplied";
}

TEST_F(RealDataCli, NightBurstUncalibrated) {
    fs::path out;
    ASSERT_EQ(runCli("2026-12-11_21-59-36", "--no-calibration --max-frames 15", &out), 0);
    const json rep = readJson(out / "report.json");
    EXPECT_EQ(rep["noiseModel"]["source"], "hal-noise-profile (uncalibrated)");
}

TEST_F(RealDataCli, HandheldBurst) {
    fs::path out;
    ASSERT_EQ(runCli("2026-12-11_21-54-46", "--calibration \"" + calDir().string() + "\"", &out), 0);
    const json rep = readJson(out / "report.json");
    std::vector<double> r;
    for (const auto& a : rep["alignment"]) r.push_back(a["medianResidualRatio"].get<double>());
    ASSERT_FALSE(r.empty());
    std::sort(r.begin(), r.end());
    EXPECT_LE(r[r.size() / 2], 2.0);
}

TEST_F(RealDataCli, FlatBurst) {
    fs::path out;
    EXPECT_EQ(runCli("2026-12-11_21-53-02", "--calibration \"" + calDir().string() + "\"", &out), 0);
}
