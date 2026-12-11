#include <gtest/gtest.h>

#include <cstdlib>
#include <filesystem>
#include <functional>
#include <fstream>
#include <iterator>
#include <cstdint>
#include <vector>
#include <sstream>

#include <nlohmann/json.hpp>

#include "edgecam/io.h"
#include "synthetic.h"
#include "tiff.h"

namespace fs = std::filesystem;
using nlohmann::json;
using namespace edgecam;
using namespace edgecam::testing;

namespace {

json readJson(const std::string& folder) {
    std::ifstream in(fs::path(folder) / "burst.json");
    return json::parse(in);
}
void writeJson(const std::string& folder, const json& j) {
    std::ofstream out(fs::path(folder) / "burst.json", std::ios::trunc);
    out << j.dump(2);
}
std::string makeFolder(const std::string& name, const SyntheticSpec& spec, SyntheticBurst* keep = nullptr) {
    const std::string dir = makeTempDir(name);
    SyntheticBurst b = makeSyntheticBurst(spec);
    EXPECT_TRUE(writeSyntheticFolder(b, dir).ok());
    if (keep != nullptr) *keep = std::move(b);
    return dir;
}
SyntheticSpec smallSpec() {
    SyntheticSpec s;
    s.width = 64; s.height = 48;
    return s;
}

}  // namespace

TEST(Io, LoadsSyntheticFolder) {
    SyntheticBurst b;
    SyntheticSpec spec = smallSpec();
    spec.shiftsRaw = {{0, 0}, {2, 0}, {0, 2}};
    const std::string dir = makeFolder("io_loads", spec, &b);
    BurstInput out;
    const Status s = loadBurstFolder(dir, 15, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_EQ(out.frames.size(), 8u);
    EXPECT_EQ(out.pixels, b.input.pixels);
    EXPECT_EQ(out.width, 64); EXPECT_EQ(out.height, 48); EXPECT_EQ(out.cfa, Cfa::kGBRG);
    EXPECT_EQ(out.cameraId, b.input.cameraId); EXPECT_EQ(out.model, b.input.model);
    EXPECT_EQ(out.buildFingerprint, b.input.buildFingerprint); EXPECT_EQ(out.sourceFolder, dir);
    for (size_t i = 0; i < out.frames.size(); ++i) {
        const FrameMetadata &x = out.frames[i], &y = b.input.frames[i];
        EXPECT_EQ(x.timestampNs, y.timestampNs); EXPECT_EQ(x.exposureNs, y.exposureNs); EXPECT_EQ(x.iso, y.iso);
        EXPECT_EQ(x.blackLevel, y.blackLevel); EXPECT_EQ(x.whiteLevel, y.whiteLevel);
        EXPECT_EQ(x.halNoiseProfile, y.halNoiseProfile); EXPECT_EQ(x.neutral, y.neutral);
        EXPECT_EQ(x.colorTransform, y.colorTransform);
    }
    EXPECT_EQ(out.color.colorMatrix1, b.input.color.colorMatrix1);
    EXPECT_EQ(out.color.forwardMatrix2, b.input.color.forwardMatrix2);
    EXPECT_EQ(out.color.calibrationIlluminant1, 17); EXPECT_EQ(out.color.calibrationIlluminant2, 21);
    EXPECT_EQ(out.color.defaultCropOrigin, b.input.color.defaultCropOrigin);
    EXPECT_EQ(out.color.defaultCropSize, b.input.color.defaultCropSize);
    EXPECT_EQ(out.color.model, "synthetic");
}

TEST(Io, MaxFramesLimitsTheLoad) {
    SyntheticBurst b;
    const std::string dir = makeFolder("io_max", smallSpec(), &b);
    BurstInput out;
    ASSERT_TRUE(loadBurstFolder(dir, 3, &out).ok());
    ASSERT_EQ(out.frames.size(), 3u);
    EXPECT_EQ(out.pixels.size(), 3u * 64 * 48);
    EXPECT_EQ(out.frames[2].timestampNs, b.input.frames[2].timestampNs);
    EXPECT_EQ(out.framesAvailable, 8);   // usable frames in the burst, not the 3 loaded
    EXPECT_FALSE(loadBurstFolder(dir, 0, &out).ok());
}

TEST(Io, SelectsFirstCompleteFrames) {
    SyntheticBurst b;
    const std::string dir = makeFolder("io_select", smallSpec(), &b);
    json j = readJson(dir);
    j["frames"][1]["dropped"] = true;
    j["frames"][2]["complete"] = false;
    j["frames"][3]["file"] = nullptr;
    writeJson(dir, j);
    BurstInput out;
    const Status s = loadBurstFolder(dir, 3, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_EQ(out.frames.size(), 3u);
    EXPECT_EQ(out.framesAvailable, 5);   // 8 minus the dropped, incomplete and file-less ones
    EXPECT_EQ(out.frames[0].timestampNs, b.input.frames[0].timestampNs);
    EXPECT_EQ(out.frames[1].timestampNs, b.input.frames[4].timestampNs);
    EXPECT_EQ(out.frames[2].timestampNs, b.input.frames[5].timestampNs);
    const size_t fs_ = 64 * 48;
    EXPECT_TRUE(std::equal(out.pixels.begin() + fs_, out.pixels.begin() + 2 * fs_, b.input.pixels.begin() + 4 * fs_));
}

TEST(Io, OrdersByTimestamp) {
    SyntheticBurst b;
    const std::string dir = makeFolder("io_order", smallSpec(), &b);
    json j = readJson(dir);
    std::swap(j["frames"][0], j["frames"][1]);
    writeJson(dir, j);
    BurstInput out;
    ASSERT_TRUE(loadBurstFolder(dir, 2, &out).ok());
    EXPECT_EQ(out.frames[0].timestampNs, b.input.frames[0].timestampNs);
    EXPECT_TRUE(std::equal(out.pixels.begin(), out.pixels.begin() + 64 * 48, b.input.pixels.begin()));
}

TEST(Io, DoesNotReadSkippedFrames) {
    const std::string dir = makeFolder("io_skipped", smallSpec());
    fs::remove(fs::path(dir) / "frame_07.dng");
    BurstInput out;
    const Status s = loadBurstFolder(dir, 5, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    EXPECT_EQ(out.frames.size(), 5u);
}

TEST(Io, MissingOrCorruptSelectedFrameIsInvalidInput) {
    const std::string dir = makeFolder("io_missing", smallSpec());
    fs::remove(fs::path(dir) / "frame_02.dng");
    BurstInput out;
    Status s = loadBurstFolder(dir, 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("frame_02.dng"), std::string::npos) << s.message;

    const std::string dir2 = makeFolder("io_corrupt", smallSpec());
    { std::ofstream o(fs::path(dir2) / "frame_01.dng", std::ios::trunc | std::ios::binary); o << "not a tiff at all"; }
    s = loadBurstFolder(dir2, 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("frame_01.dng"), std::string::npos) << s.message;
}

TEST(Io, ErrorsNameTheFile) {
    BurstInput out;
    Status s = loadBurstFolder(makeTempDir("io_empty"), 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("burst.json"), std::string::npos) << s.message;

    s = loadBurstFolder("/nonexistent/edgecam/folder", 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);

    std::string dir = makeFolder("io_badjson", smallSpec());
    { std::ofstream o(fs::path(dir) / "burst.json", std::ios::trunc); o << "{ not json"; }
    s = loadBurstFolder(dir, 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("burst.json"), std::string::npos) << s.message;

    dir = makeFolder("io_wrongsize", smallSpec());
    json j = readJson(dir);
    j["width"] = 128;
    writeJson(dir, j);
    s = loadBurstFolder(dir, 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("frame_00.dng"), std::string::npos) << s.message;

    dir = makeFolder("io_badcfa", smallSpec());
    j = readJson(dir);
    j["cfa"] = "XXXX";
    writeJson(dir, j);
    s = loadBurstFolder(dir, 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("burst.json"), std::string::npos) << s.message;

    dir = makeFolder("io_none", smallSpec());
    j = readJson(dir);
    for (auto& f : j["frames"]) f["complete"] = false;
    writeJson(dir, j);
    s = loadBurstFolder(dir, 5, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("no complete frames"), std::string::npos) << s.message;
    EXPECT_NE(s.message.find("burst.json"), std::string::npos) << s.message;
}

// A manifest that lies about the frame size is refused from the first DNG's header, before the frame buffer (sized from
// the manifest) is allocated: 8 frames of 16384 x 16384 would be 4 GiB.
TEST(Io, LyingManifestSizeIsRefusedBeforeAllocating) {
    const std::string dir = makeFolder("io_lying", smallSpec());
    json j = readJson(dir);
    j["width"] = 16384;
    j["height"] = 16384;
    writeJson(dir, j);
    BurstInput out;
    const Status s = loadBurstFolder(dir, 15, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_NE(s.message.find("frame_00.dng"), std::string::npos) << s.message;
    EXPECT_NE(s.message.find("does not match burst.json 16384x16384"), std::string::npos) << s.message;
    EXPECT_TRUE(out.pixels.empty());
}

// Output writers: a failure to write the file is not an invalid burst (spec 9: exit 1, not 3), so it is kInternal.
TEST(Io, WriteFailuresAreInternal) {
    const std::string missing = (fs::path(makeTempDir("io_wfail")) / "no" / "such" / "dir").string();
    FinishedOutput img;
    img.width = 4;
    img.height = 2;
    img.rgb.assign(4 * 2 * 3, 128);
    Status s = writePng(missing + "/final.png", img);
    EXPECT_EQ(s.code, StatusCode::kInternal) << s.message;
    s = writeJpeg(missing + "/final.jpg", img, 95);
    EXPECT_EQ(s.code, StatusCode::kInternal) << s.message;
    LinearOutput lin;
    lin.width = 4;
    lin.height = 2;
    lin.pixels.assign(8, 1000);
    BurstInput meta;
    meta.cfa = Cfa::kGBRG;
    FrameMetadata ref;
    ref.neutral = {1, 1, 1};
    s = writeLinearDng(missing + "/merged.dng", meta, ref, lin);
    EXPECT_EQ(s.code, StatusCode::kInternal) << s.message;
    // A malformed image is still the caller's error.
    img.rgb.pop_back();
    EXPECT_EQ(writePng(missing + "/final.png", img).code, StatusCode::kInvalidInput);
}

TEST(Io, RejectsHostileManifests) {
    BurstInput out;
    const std::string dir = makeFolder("io_hostile", smallSpec());
    json base = readJson(dir);
    auto expectInvalid = [&](const std::function<void(json&)>& mutate) {
        json j = base;
        mutate(j);
        writeJson(dir, j);
        const Status s = loadBurstFolder(dir, 5, &out);
        EXPECT_EQ(s.code, StatusCode::kInvalidInput) << j.dump().substr(0, 200);
    };
    expectInvalid([](json& j) { j["frames"][0]["file"] = "../frame_01.dng"; });
    expectInvalid([](json& j) { j["frames"] = 5; });
    expectInvalid([](json& j) { j["width"] = -4; });
    expectInvalid([](json& j) { j["width"] = 1e9; j["height"] = 1e9; });
    expectInvalid([](json& j) { j["frames"][0]["iso"] = "x"; });
    expectInvalid([](json& j) { j["frames"][0]["dynamicBlackLevel"] = json::array({1, 2}); });
    expectInvalid([](json& j) { j["frames"][0]["colorTransform"] = json::array({1, 2}); });
    expectInvalid([](json& j) { j.erase("cameraId"); });
    writeJson(dir, base);
    EXPECT_TRUE(loadBurstFolder(dir, 5, &out).ok());
}

TEST(Io, FallsBackToStaticBlackAndWhite) {
    const std::string dir = makeFolder("io_static", smallSpec());
    json j = readJson(dir);
    for (auto& f : j["frames"]) { f.erase("dynamicBlackLevel"); f.erase("dynamicWhiteLevel"); f["whiteLevel"] = 1000; f.erase("noiseProfile"); f.erase("colorTransform"); }
    writeJson(dir, j);
    BurstInput out;
    ASSERT_TRUE(loadBurstFolder(dir, 2, &out).ok());
    EXPECT_EQ(out.frames[0].blackLevel, (std::array<float, 4>{64, 64, 64, 64}));
    EXPECT_EQ(out.frames[0].whiteLevel, 1000);
    EXPECT_FALSE(out.frames[0].halNoiseProfile.has_value());
    EXPECT_FALSE(out.frames[0].colorTransform.has_value());
}

TEST(Synthetic, CalibrationLoads) {
    SyntheticSpec spec = smallSpec();
    const std::string dir = writeSyntheticCalibration(spec, makeTempDir("io_calib"));
    const CalibrationLoad l = loadCalibration(dir);
    ASSERT_EQ(l.error, CalibrationError::kNone) << l.message;
    ASSERT_EQ(l.calibration->noise.size(), 1u);
    EXPECT_EQ(l.calibration->noise[0].iso, spec.iso);
    EXPECT_DOUBLE_EQ(l.calibration->noise[0].a[2], spec.a);
}

TEST(Synthetic, NoiseMatchesModelAndShiftsAreExact) {
    SyntheticSpec spec; spec.width = 128; spec.height = 96; spec.frames = 2; spec.shiftsRaw = {{0, 0}, {4, 2}};
    spec.noise = false;
    const SyntheticBurst clean = makeSyntheticBurst(spec);
    const size_t n = size_t(128) * 96;
    for (int y = 0; y < 96; ++y)
        for (int x = 0; x < 128; ++x) {
            const int sx = (x - 4 + 128) % 128, sy = (y - 2 + 96) % 96;
            ASSERT_EQ(clean.input.pixels[n + size_t(y) * 128 + x], clean.input.pixels[size_t(sy) * 128 + sx]);
        }
    spec.noise = true; spec.shiftsRaw.clear();
    const SyntheticBurst noisy = makeSyntheticBurst(spec);
    double sumSq = 0, expected = 0;
    for (size_t i = 0; i < n; ++i) {
        const double d = double(noisy.input.pixels[i]) - 64.0 - double(noisy.cleanReference[i]);
        sumSq += d * d; expected += spec.a * noisy.cleanReference[i] + spec.b;
    }
    EXPECT_NEAR(sumSq / expected, 1.0, 0.05);
}

TEST(RealData, LoadsNightBurst) {
    const char* data = std::getenv("EDGECAM_DATA");
    if (data == nullptr || data[0] == '\0') GTEST_SKIP() << "EDGECAM_DATA not set";
    const std::string dir = std::string(data) + "/bursts/2026-12-11_21-59-36";
    if (!fs::exists(dir)) GTEST_SKIP() << dir << " not present";
    BurstInput out;
    const Status s = loadBurstFolder(dir, 15, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_EQ(out.frames.size(), 15u);
    EXPECT_EQ(out.width, 4096); EXPECT_EQ(out.height, 3072); EXPECT_EQ(out.cfa, Cfa::kGBRG);
    EXPECT_EQ(out.pixels.size(), size_t(15) * 4096 * 3072);
    int64_t prev = 0;
    for (const FrameMetadata& f : out.frames) {
        EXPECT_EQ(f.iso, 25600);
        EXPECT_EQ(f.whiteLevel, 1023);
        for (float bl : f.blackLevel) { EXPECT_GE(bl, 64.f); EXPECT_LE(bl, 65.f); }
        EXPECT_GT(f.timestampNs, prev); prev = f.timestampNs;
        EXPECT_TRUE(f.halNoiseProfile.has_value());
        EXPECT_TRUE(f.colorTransform.has_value());
    }
    EXPECT_EQ(out.color.defaultCropOrigin, (std::array<int, 2>{8, 8}));
    EXPECT_EQ(out.color.defaultCropSize, (std::array<int, 2>{4080, 3056}));
    EXPECT_TRUE(out.color.colorMatrix1.has_value());
}

// M4 Task 4: FNumber (33437, RATIONAL) of each DNG sets fNumber; a DNG without it leaves it empty.
TEST(Loader, FNumberFromDng) {
    SyntheticSpec spec = smallSpec();
    spec.frames = 3;
    spec.fNumber = 1.8;
    SyntheticBurst b;
    const std::string dir = makeFolder("io_fnumber", spec, &b);
    ASSERT_TRUE(b.input.frames[0].fNumber.has_value());   // makeSyntheticBurst sets it (ruling N12)
    BurstInput out;
    Status s = loadBurstFolder(dir, 15, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    for (const FrameMetadata& f : out.frames) {
        ASSERT_TRUE(f.fNumber.has_value());
        EXPECT_DOUBLE_EQ(*f.fNumber, 1.8);
    }
    // The header carries it too.
    edgecam::tiff::DngHeader h;
    ASSERT_TRUE(edgecam::tiff::readDngHeader(dir + "/frame_00.dng", &h).ok());
    ASSERT_TRUE(h.fNumber.has_value());
    EXPECT_DOUBLE_EQ(*h.fNumber, 1.8);

    const std::string plain = makeFolder("io_fnumber_none", smallSpec());
    ASSERT_TRUE(loadBurstFolder(plain, 15, &out).ok());
    for (const FrameMetadata& f : out.frames) EXPECT_FALSE(f.fNumber.has_value());
}

// Sets the FNumber (33437) RATIONAL of a little-endian classic TIFF to num/den in place; false if the tag is absent.
bool patchFNumber(const std::string& path, uint32_t num, uint32_t den) {
    std::fstream f(path, std::ios::in | std::ios::out | std::ios::binary);
    std::vector<char> d((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
    auto u16 = [&](size_t o) { return uint32_t(uint8_t(d[o])) | (uint32_t(uint8_t(d[o + 1])) << 8); };
    auto u32 = [&](size_t o) { return u16(o) | (u16(o + 2) << 16); };
    if (d.size() < 8 || d[0] != 'I') return false;
    const size_t ifd = u32(4);
    for (uint32_t i = 0; i < u16(ifd); ++i) {
        const size_t e = ifd + 2 + 12 * size_t(i);
        if (u16(e) != 33437) continue;
        const size_t at = u32(e + 8);
        const char bytes[8] = {char(num), char(num >> 8), char(num >> 16), char(num >> 24),
                               char(den), char(den >> 8), char(den >> 16), char(den >> 24)};
        f.clear();
        f.seekp(std::streamoff(at));
        f.write(bytes, 8);
        return bool(f);
    }
    return false;
}

// Ruling (Task 4 review): an unusable DNG FNumber (0/0, 0/1) is absent, not a refusal; "lensAperture" then applies.
TEST(Loader, InvalidFNumberIsAbsent) {
    SyntheticSpec spec = smallSpec();
    spec.frames = 3;
    spec.fNumber = 1.8;
    const std::string dir = makeFolder("io_fnumber_invalid", spec);
    ASSERT_TRUE(patchFNumber(dir + "/frame_00.dng", 0, 0));
    ASSERT_TRUE(patchFNumber(dir + "/frame_01.dng", 0, 1));
    edgecam::tiff::DngHeader h;
    const Status hs = edgecam::tiff::readDngHeader(dir + "/frame_00.dng", &h);
    ASSERT_TRUE(hs.ok()) << hs.message;
    EXPECT_FALSE(h.fNumber.has_value());
    ASSERT_TRUE(edgecam::tiff::readDngHeader(dir + "/frame_01.dng", &h).ok());
    EXPECT_FALSE(h.fNumber.has_value());

    BurstInput out;
    Status s = loadBurstFolder(dir, 15, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_EQ(out.frames.size(), 3u);
    EXPECT_FALSE(out.frames[0].fNumber.has_value());
    EXPECT_FALSE(out.frames[1].fNumber.has_value());
    ASSERT_TRUE(out.frames[2].fNumber.has_value());
    EXPECT_DOUBLE_EQ(*out.frames[2].fNumber, 1.8);

    // With "lensAperture" in burst.json, the frame whose DNG FNumber is unusable takes it.
    nlohmann::json doc;
    {
        std::ifstream in(dir + "/burst.json");
        in >> doc;
    }
    doc["frames"][0]["lensAperture"] = 2.2;
    {
        std::ofstream o(dir + "/burst.json");
        o << doc.dump(2);
    }
    s = loadBurstFolder(dir, 15, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_TRUE(out.frames[0].fNumber.has_value());
    EXPECT_DOUBLE_EQ(*out.frames[0].fNumber, 2.2);
}

// Ruling N9: real-data suites are named RealData*.
TEST(RealDataLoader, FNumberFromDng) {
    const char* data = std::getenv("EDGECAM_DATA");
    if (data == nullptr || data[0] == '\0') GTEST_SKIP() << "EDGECAM_DATA not set";
    const std::string dir = std::string(data) + "/bursts/2026-12-11_21-59-36";
    if (!fs::exists(dir)) GTEST_SKIP() << dir << " not present";
    BurstInput out;
    const Status s = loadBurstFolder(dir, 2, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_FALSE(out.frames.empty());
    for (const FrameMetadata& f : out.frames) {
        ASSERT_TRUE(f.fNumber.has_value());
        EXPECT_DOUBLE_EQ(*f.fNumber, 1.8);
    }
}
