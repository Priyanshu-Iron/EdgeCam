#include "edgecam/calibration.h"

#include <gtest/gtest.h>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <functional>
#include <iterator>
#include <random>
#include <string>
#include <vector>

#include "testdata.h"

namespace fs = std::filesystem;
using edgecam::CalibrationError;
using edgecam::loadCalibration;
using nlohmann::json;

namespace {

fs::path fixtureDir() { return fs::path(edgecam::test::testdataDir()) / "calibration_v1" / "0"; }

std::vector<char> readBytes(const fs::path& p) {
    std::ifstream in(p, std::ios::binary);
    return {std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>()};
}

void writeBytes(const fs::path& p, const std::vector<char>& data) {
    std::ofstream out(p, std::ios::binary | std::ios::trunc);
    out.write(data.data(), static_cast<std::streamsize>(data.size()));
}

void putU32(std::vector<char>& data, size_t offset, uint32_t v) {
    for (int i = 0; i < 4; ++i) data[offset + i] = static_cast<char>((v >> (8 * i)) & 0xFF);
}

/** A private copy of the shared fixture in a temporary folder, removed afterwards. */
class CalibrationLoader : public ::testing::Test {
protected:
    void SetUp() override {
        static std::atomic<int> counter{0};
        const auto* info = ::testing::UnitTest::GetInstance()->current_test_info();
        dir_ = fs::temp_directory_path() /
               ("edgecam_calibration_" + std::string(info->name()) + "_" +
                std::to_string(std::random_device{}()) + "_" + std::to_string(counter++));
        fs::remove_all(dir_);
        fs::create_directories(dir_);
        ASSERT_TRUE(fs::is_regular_file(fixtureDir() / "calibration.json")) << fixtureDir();
        fs::copy(fixtureDir(), dir_, fs::copy_options::recursive);
    }
    void TearDown() override {
        std::error_code ec;
        fs::remove_all(dir_, ec);
    }

    json readJson() const {
        std::ifstream in(dir_ / "calibration.json");
        return json::parse(in);
    }
    void writeJson(const json& doc) const {
        std::ofstream out(dir_ / "calibration.json", std::ios::trunc);
        out << doc.dump(2);
    }
    template <typename F>
    void mutateJson(F f) const {
        json doc = readJson();
        f(doc);
        writeJson(doc);
    }
    edgecam::CalibrationLoad load() const { return loadCalibration(dir_.string()); }

    fs::path dir_;
};

TEST_F(CalibrationLoader, LoadsFixture) {
    const auto r = loadCalibration(fixtureDir().string());
    ASSERT_EQ(r.error, CalibrationError::kNone) << r.message;
    ASSERT_TRUE(r.calibration.has_value());
    const auto& c = *r.calibration;
    EXPECT_EQ(c.schemaVersion, 1);
    EXPECT_EQ(c.cameraId, "0");
    EXPECT_EQ(c.source, "calibration-run");
    EXPECT_EQ(c.model, "motorola edge 70");
    EXPECT_EQ(c.buildFingerprint, "fixture/fingerprint");
    EXPECT_EQ(c.sensor.width, 64);
    EXPECT_EQ(c.sensor.height, 48);
    EXPECT_EQ(c.sensor.cfa, "GBRG");
    EXPECT_EQ(c.sensor.whiteLevel, 1023);
    EXPECT_EQ(c.sensor.blackLevel[0], 64.0);  // an int in a number[] field

    ASSERT_EQ(c.noise.size(), 2u);
    EXPECT_EQ(c.noise[0].iso, 100);
    EXPECT_EQ(c.noise[1].iso, 1600);
    EXPECT_EQ(c.noise[1].exposureNs, 10000000);
    EXPECT_EQ(c.noise[1].a[2], 1.8);
    EXPECT_EQ(c.noise[1].b[3], 8.3);
    EXPECT_EQ(c.noise[1].signalRangeDn[1], 700.0);
    EXPECT_EQ(c.noise[1].points, 18);
    EXPECT_EQ(c.noise[1].fitRmsRelative, 0.12);
    EXPECT_EQ(c.noise[1].fitQuality, "fair");
    EXPECT_EQ(c.noise[1].spatialCorrelationFactor, 1.25);
    EXPECT_EQ(c.noise[1].noiseShape[0], 1.4);
    EXPECT_EQ(c.noise[0].noiseShape[7], 1.0);  // ints in a number[] field
    ASSERT_TRUE(c.noise[1].halRatio.has_value());
    EXPECT_EQ(*c.noise[1].halRatio, 0.47);

    ASSERT_EQ(c.darkCurrent.size(), 1u);
    EXPECT_EQ(c.darkCurrent[0].iso, 1600);
    EXPECT_EQ(c.darkCurrent[0].exposuresNs, (std::vector<int64_t>{10000000, 2000000000}));
    EXPECT_EQ(c.darkCurrent[0].varianceDn2[1][0], 10);
    EXPECT_EQ(c.darkCurrent[0].meanOffsetDn[1][3], 0.5);

    EXPECT_EQ(c.hotPixelStatus, "measured");
    EXPECT_EQ(c.hotPixelDetectionSigma, 8.0);
    ASSERT_EQ(c.hotPixels.size(), 3u);
    const edgecam::HotPixel expected[3] = {{5, 7, 10.0f, 0.0f}, {20, 7, 0.0f, 40.0f}, {63, 47, 2.5f, 1.5f}};
    for (int i = 0; i < 3; ++i) {
        EXPECT_EQ(c.hotPixels[i].x, expected[i].x) << i;
        EXPECT_EQ(c.hotPixels[i].y, expected[i].y) << i;
        EXPECT_EQ(c.hotPixels[i].offsetDn100, expected[i].offsetDn100) << i;
        EXPECT_EQ(c.hotPixels[i].rateDnPerS100, expected[i].rateDnPerS100) << i;
    }

    EXPECT_EQ(c.shading.status, "measured");
    EXPECT_EQ(c.shading.reason, "");
    ASSERT_TRUE(c.shading.rawShadingApplied.has_value());
    EXPECT_EQ(*c.shading.rawShadingApplied, false);
    EXPECT_EQ(c.shading.gridWidth, 4);
    EXPECT_EQ(c.shading.gridHeight, 3);
    ASSERT_EQ(c.shading.gains.size(), 4u * 3u * 4u);
    EXPECT_NEAR(c.shading.gains[((2 * 4) + 3) * 4 + 1], 1.51, 1e-6);

    EXPECT_EQ(c.halHotPixelVerdict, "inconclusive");
    ASSERT_EQ(c.skipped.size(), 2u);
    EXPECT_EQ(c.skipped[0].first, "colour");
    EXPECT_EQ(c.skipped[0].second, "no ColorChecker available");
}

TEST_F(CalibrationLoader, RefusesSchema2) {
    mutateJson([](json& d) { d["schemaVersion"] = 2; });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kUnsupportedSchema);
    EXPECT_EQ(r.message, "calibration schema 2 is not supported (expected 1)");
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, RefusesSchema2EvenWithOtherKeysMissing) {
    mutateJson([](json& d) {
        d["schemaVersion"] = 2;
        d.erase("noise");
    });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kUnsupportedSchema);
    EXPECT_EQ(r.message, "calibration schema 2 is not supported (expected 1)");
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, MissingSchemaVersionIsMalformed) {
    mutateJson([](json& d) { d.erase("schemaVersion"); });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kMalformed);
    EXPECT_NE(r.message.find("schemaVersion"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, NotFound) {
    const auto r = loadCalibration((dir_ / "no_such_camera").string());
    EXPECT_EQ(r.error, CalibrationError::kNotFound);
    EXPECT_NE(r.message.find("calibration.json"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, MalformedJson) {
    auto text = readBytes(dir_ / "calibration.json");
    text.resize(text.size() / 2);
    writeBytes(dir_ / "calibration.json", text);
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kMalformed);
    EXPECT_FALSE(r.message.empty());
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, RootNotAnObjectIsMalformed) {
    writeBytes(dir_ / "calibration.json", {'[', '1', ']'});
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kMalformed);
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, WrongArrayLength) {
    mutateJson([](json& d) { d["noise"]["isos"][0]["a"] = {0.1, 0.11, 0.12}; });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kMalformed);
    EXPECT_NE(r.message.find("noise.isos[0].a"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, MissingRequiredKeyIsNamed) {
    mutateJson([](json& d) { d["sensor"].erase("width"); });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kMalformed);
    EXPECT_NE(r.message.find("sensor.width"), std::string::npos) << r.message;
}

TEST_F(CalibrationLoader, WrongTypesNeverThrow) {
    const std::vector<std::function<void(json&)>> mutations = {
        [](json& d) { d["noise"]["isos"] = json::object(); },
        [](json& d) { d["noise"]["isos"] = json::array(); },
        [](json& d) { d["noise"]["isos"][0] = "x"; },
        [](json& d) { d["noise"]["isos"][1]["iso"] = 100; },  // not ascending
        [](json& d) { d["noise"]["isos"][0]["b"][0] = -1; },
        [](json& d) { d["noise"]["isos"][0]["points"] = 1.5; },
        [](json& d) { d["noise"]["isos"][0]["exposureNs"] = 1e30; },
        [](json& d) { d["noise"]["darkCurrent"][0]["varianceDn2"] = {{1, 2, 3, 4}}; },
        [](json& d) { d["noise"]["darkCurrent"][0]["exposuresNs"] = {5, 5}; },
        [](json& d) { d["sensor"] = 7; },
        [](json& d) { d["sensor"]["cfa"] = "RGBW"; },
        [](json& d) { d["sensor"]["width"] = 4294967296.0; },
        [](json& d) { d["sensor"]["width"] = 18446744073709551615ull; },
        [](json& d) { d["hotPixels"]["status"] = "maybe"; },
        [](json& d) { d["shading"]["rawShadingApplied"] = 0; },
        [](json& d) { d["halHotPixelCorrection"]["verdict"] = "yes"; },
        [](json& d) { d["skipped"] = {{{"item", "x"}}}; },
        [](json& d) { d["cameraId"] = nullptr; },
    };
    const json original = readJson();
    for (size_t i = 0; i < mutations.size(); ++i) {
        json doc = original;
        mutations[i](doc);
        writeJson(doc);
        edgecam::CalibrationLoad r;
        EXPECT_NO_THROW(r = load()) << i;
        EXPECT_EQ(r.error, CalibrationError::kMalformed) << i << ": " << r.message;
        EXPECT_FALSE(r.message.empty()) << i;
        EXPECT_FALSE(r.calibration.has_value()) << i;
    }
}

TEST_F(CalibrationLoader, AbsentNullableKeysReadAsNull) {
    mutateJson([](json& d) {
        d["noise"]["isos"][0].erase("halRatio");
        d["hotPixels"].erase("reason");
        d["shading"].erase("reason");
        d["shading"].erase("rawCornerToCentre");
        d["shading"].erase("halMapCornerToCentre");
        d["shading"].erase("iso");
        d["halHotPixelCorrection"].erase("reason");
        d["noise"]["isos"][1]["halRatio"] = nullptr;
    });
    const auto r = load();
    ASSERT_EQ(r.error, CalibrationError::kNone) << r.message;
    EXPECT_FALSE(r.calibration->noise[0].halRatio.has_value());
    EXPECT_FALSE(r.calibration->noise[1].halRatio.has_value());
    EXPECT_EQ(r.calibration->shading.reason, "");
}

TEST_F(CalibrationLoader, AbsentRawShadingAppliedReadsAsNull) {
    mutateJson([](json& d) { d["shading"].erase("rawShadingApplied"); });
    const auto r = load();
    ASSERT_EQ(r.error, CalibrationError::kNone) << r.message;
    EXPECT_FALSE(r.calibration->shading.rawShadingApplied.has_value());
}

TEST_F(CalibrationLoader, MissingBinary) {
    fs::remove(dir_ / "hotpixels.bin");
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kMissingFile);
    EXPECT_NE(r.message.find("hotpixels.bin"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, MeasuredWithNullFileIsMalformed) {
    mutateJson([](json& d) { d["hotPixels"]["file"] = nullptr; });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kMalformed);
    EXPECT_NE(r.message.find("hotPixels.file"), std::string::npos) << r.message;
}

// M1: a file key must be a bare file name; the loader never follows it out of the camera folder.
TEST_F(CalibrationLoader, FileKeyMustBeABareName) {
    fs::copy_file(dir_ / "hotpixels.bin", dir_.parent_path() / "hotpixels.bin", fs::copy_options::overwrite_existing);
    const std::string absolute = (dir_.parent_path() / "hotpixels.bin").string();
    for (const std::string& bad : {std::string("../hotpixels.bin"), absolute, std::string("sub/hotpixels.bin"),
                                  std::string("sub\\hotpixels.bin"), std::string("."), std::string("..")}) {
        for (const std::string& key : {std::string("hotPixels"), std::string("shading")}) {
            const json original = readJson();
            mutateJson([&](json& d) { d[key]["file"] = bad; });
            const auto r = load();
            EXPECT_EQ(r.error, CalibrationError::kMalformed) << key << " " << bad << ": " << r.message;
            EXPECT_NE(r.message.find(key + ".file"), std::string::npos) << r.message;
            EXPECT_NE(r.message.find("bare file name"), std::string::npos) << r.message;
            EXPECT_FALSE(r.calibration.has_value());
            writeJson(original);
        }
    }
    std::error_code ec;
    fs::remove(dir_.parent_path() / "hotpixels.bin", ec);
}

TEST_F(CalibrationLoader, TruncatedHotPixels) {
    auto data = readBytes(dir_ / "hotpixels.bin");
    data.resize(data.size() - 5);
    writeBytes(dir_ / "hotpixels.bin", data);
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kBadBinary);
    EXPECT_NE(r.message.find("hotpixels.bin"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, HotPixelCountMismatch) {
    mutateJson([](json& d) { d["hotPixels"]["count"] = 2; });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kBadBinary);
}

TEST_F(CalibrationLoader, HotPixelOutsideSensor) {
    mutateJson([](json& d) { d["sensor"]["width"] = 63; });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kBadBinary);
    EXPECT_NE(r.message.find("63x48"), std::string::npos) << r.message;
}

TEST_F(CalibrationLoader, UnsortedHotPixels) {
    auto data = readBytes(dir_ / "hotpixels.bin");
    // Swap records 0 and 1 (12 bytes each, starting at offset 12).
    std::swap_ranges(data.begin() + 12, data.begin() + 24, data.begin() + 24);
    writeBytes(dir_ / "hotpixels.bin", data);
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kBadBinary);
}

TEST_F(CalibrationLoader, WrongShadingMagic) {
    auto data = readBytes(dir_ / "shading_gain.bin");
    data[3] = 'X';
    writeBytes(dir_ / "shading_gain.bin", data);
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kBadBinary);
    EXPECT_NE(r.message.find("shading_gain.bin"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, WrongShadingVersion) {
    auto data = readBytes(dir_ / "shading_gain.bin");
    putU32(data, 4, 2);
    writeBytes(dir_ / "shading_gain.bin", data);
    EXPECT_EQ(load().error, CalibrationError::kBadBinary);
}

TEST_F(CalibrationLoader, GridMismatch) {
    mutateJson([](json& d) { d["shading"]["gridWidth"] = 5; });
    const auto r = load();
    EXPECT_EQ(r.error, CalibrationError::kBadBinary);
    EXPECT_NE(r.message.find("4x3"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

TEST_F(CalibrationLoader, NonPositiveGain) {
    auto data = readBytes(dir_ / "shading_gain.bin");
    putU32(data, 16 + 4 * 5, 0);  // gain 5 = 0.0f
    writeBytes(dir_ / "shading_gain.bin", data);
    EXPECT_EQ(load().error, CalibrationError::kBadBinary);
}

TEST_F(CalibrationLoader, SkippedItemsNeedNoBinaries) {
    fs::remove(dir_ / "hotpixels.bin");
    fs::remove(dir_ / "shading_gain.bin");
    mutateJson([](json& d) {
        d["hotPixels"]["status"] = "skipped";
        d["hotPixels"]["reason"] = "no ladder";
        d["hotPixels"]["file"] = nullptr;
        d["hotPixels"]["count"] = 0;
        d["shading"]["status"] = "inconclusive";
        d["shading"]["reason"] = "uneven flat";
        d["shading"]["file"] = nullptr;
        d["shading"]["gridWidth"] = 0;
        d["shading"]["gridHeight"] = 0;
    });
    const auto r = load();
    ASSERT_EQ(r.error, CalibrationError::kNone) << r.message;
    EXPECT_EQ(r.calibration->hotPixelStatus, "skipped");
    EXPECT_TRUE(r.calibration->hotPixels.empty());
    EXPECT_EQ(r.calibration->shading.status, "inconclusive");
    EXPECT_EQ(r.calibration->shading.reason, "uneven flat");
    EXPECT_TRUE(r.calibration->shading.gains.empty());
}

TEST_F(CalibrationLoader, UnknownKeysIgnored) {
    mutateJson([](json& d) {
        d["futureKey"] = {{"nested", {1, 2, 3}}};
        d["sensor"]["futureSensorKey"] = "x";
        d["noise"]["isos"][0]["futureIsoKey"] = 1;
        d["shading"]["futureShadingKey"] = nullptr;
    });
    const auto r = load();
    ASSERT_EQ(r.error, CalibrationError::kNone) << r.message;
    EXPECT_EQ(r.calibration->noise.size(), 2u);
}

// A store written by another reader's tooling (e.g. the Python schema-2 copy that the
// cross-reader check passes in); skipped unless EDGECAM_SCHEMA2_STORE is set.
TEST(CalibrationExternalStore, RefusesSchema2StoreWhenPresent) {
    const char* dir = std::getenv("EDGECAM_SCHEMA2_STORE");
    if (dir == nullptr || dir[0] == '\0') GTEST_SKIP() << "EDGECAM_SCHEMA2_STORE not set";
    const auto r = loadCalibration(dir);
    EXPECT_EQ(r.error, CalibrationError::kUnsupportedSchema) << r.message;
    EXPECT_EQ(r.message, "calibration schema 2 is not supported (expected 1)");
    EXPECT_FALSE(r.calibration.has_value());
}

// A Python-written copy whose hotPixels.file or shading.file is not a bare name (the cross-reader check passes it
// in); skipped unless EDGECAM_BAD_FILE_STORE is set.
TEST(CalibrationExternalStore, RejectsBadFileStoreWhenPresent) {
    const char* dir = std::getenv("EDGECAM_BAD_FILE_STORE");
    if (dir == nullptr || dir[0] == '\0') GTEST_SKIP() << "EDGECAM_BAD_FILE_STORE not set";
    const auto r = loadCalibration(dir);
    EXPECT_EQ(r.error, CalibrationError::kMalformed) << r.message;
    EXPECT_NE(r.message.find(".file"), std::string::npos) << r.message;
    EXPECT_NE(r.message.find("bare file name"), std::string::npos) << r.message;
    EXPECT_FALSE(r.calibration.has_value());
}

// The provisional store calibrate.py builds from M0 data: $EDGECAM_STORE, else
// $EDGECAM_DATA/calibration/provisional/0. Skipped when absent.
TEST(RealDataCalibration, LoadsProvisionalStoreWhenPresent) {
    fs::path dir;
    if (const char* store = std::getenv("EDGECAM_STORE"); store != nullptr && store[0] != '\0') {
        dir = store;
    } else if (const char* data = std::getenv("EDGECAM_DATA"); data != nullptr && data[0] != '\0') {
        dir = fs::path(data) / "calibration" / "provisional" / "0";
    }
    if (dir.empty() || !fs::is_regular_file(dir / "calibration.json")) {
        GTEST_SKIP() << "no provisional calibration store at '" << dir.string() << "'";
    }
    const auto r = loadCalibration(dir.string());
    ASSERT_EQ(r.error, CalibrationError::kNone) << r.message;
    std::ifstream in(dir / "calibration.json");
    const json doc = json::parse(in);
    EXPECT_EQ(r.calibration->sensor.width, doc.at("sensor").at("width").get<int>());
    EXPECT_GT(r.calibration->sensor.width, 0);
    EXPECT_FALSE(r.calibration->noise.empty());
}

TEST(Testdata, TestdataEnvOverride) {
    // EDGECAM_TESTDATA, when set, replaces the compile-time folder: load the fixture from a temporary copy.
    const fs::path root = fs::temp_directory_path() / ("edgecam_testdata_env_" + std::to_string(std::random_device{}()));
    fs::remove_all(root);
    fs::create_directories(root / "calibration_v1");
    fs::copy(fixtureDir(), root / "calibration_v1" / "0", fs::copy_options::recursive);
    const char* old = std::getenv("EDGECAM_TESTDATA");
    const std::string saved = old != nullptr ? old : "";
    setenv("EDGECAM_TESTDATA", root.c_str(), 1);
    EXPECT_EQ(edgecam::test::testdataDir(), root.string());
    const auto r = loadCalibration(fixtureDir().string());
    if (old != nullptr) setenv("EDGECAM_TESTDATA", saved.c_str(), 1); else unsetenv("EDGECAM_TESTDATA");
    fs::remove_all(root);
    ASSERT_TRUE(r.calibration.has_value());
    EXPECT_GT(r.calibration->sensor.width, 0);
}

}  // namespace
