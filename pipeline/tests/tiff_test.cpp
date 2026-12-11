#include <gtest/gtest.h>

#include <cmath>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

#include "../src/tiff.h"
#include "testdata.h"

namespace fs = std::filesystem;
using namespace edgecam;
using namespace edgecam::tiff;

namespace {

std::string tempPath(const std::string& name) {
    const fs::path dir = fs::temp_directory_path() / "edgecam_tiff_test";
    fs::create_directories(dir);
    return (dir / name).string();
}

std::vector<uint8_t> slurp(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    return {std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>()};
}

void spit(const std::string& path, const std::vector<uint8_t>& bytes) {
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    out.write(reinterpret_cast<const char*>(bytes.data()), static_cast<std::streamsize>(bytes.size()));
}

std::vector<uint16_t> testPixels(int w, int h) {
    std::vector<uint16_t> p(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) p[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>((x * 7 + y * 13) & 0xFFFF);
    return p;
}

DngWriteSpec roundTripSpec(const uint16_t* pixels) {
    DngWriteSpec s;
    s.width = 64; s.height = 48; s.cfa = Cfa::kGBRG; s.pixels = pixels; s.whiteLevel = 65535;
    s.asShotNeutral = {0.667f, 1.0f, 0.713f};
    s.color.colorMatrix1 = std::array<double, 9>{0.7, -0.1, 0.05, -0.3, 1.1, 0.2, 0.01, 0.1, 0.9};
    s.color.colorMatrix2 = std::array<double, 9>{0.6, -0.2, 0.15, -0.4, 1.2, 0.1, 0.02, 0.15, 0.8};
    s.color.forwardMatrix1 = std::array<double, 9>{0.5469, 0.3, 0.1, 0.2, 0.7, 0.1, 0.0, 0.1, 0.8};
    s.color.forwardMatrix2 = std::array<double, 9>{0.4, 0.4, 0.15, 0.25, 0.6, 0.15, 0.05, 0.05, 0.75};
    s.color.calibrationIlluminant1 = 17; s.color.calibrationIlluminant2 = 21;
    s.color.defaultCropOrigin = {8, 8}; s.color.defaultCropSize = {48, 32};
    s.color.make = "Acme"; s.color.model = "Cam 1"; s.color.uniqueCameraModel = "Acme Cam 1";
    s.exposureSeconds = 0.01; s.iso = 100; s.software = "edgecam";
    return s;
}

// Byte-by-byte TIFF builder for the big-endian tiled test.
struct Be {
    std::vector<uint8_t> b;
    void u16(uint16_t v) { b.push_back(uint8_t(v >> 8)); b.push_back(uint8_t(v)); }
    void u32(uint32_t v) { u16(uint16_t(v >> 16)); u16(uint16_t(v)); }
    void entry(uint16_t tag, uint16_t type, uint32_t count, uint32_t value) {
        u16(tag); u16(type); u32(count);
        if (type == 3 && count == 1) { u16(uint16_t(value)); u16(0); } else u32(value);
    }
};

std::vector<uint8_t> bigEndianTiled(int w, int h, int tile, const std::vector<uint16_t>& px, int compression = 1, int bits = 16) {
    const int across = (w + tile - 1) / tile, down = (h + tile - 1) / tile, nTiles = across * down;
    const int nEntries = 14;
    const uint32_t ifdOff = 8, ifdSize = 2 + 12 * nEntries + 4;
    const uint32_t offsetsAt = ifdOff + ifdSize, countsAt = offsetsAt + 4 * nTiles, dimAt = countsAt + 4 * nTiles;
    const uint32_t patAt = dimAt + 4;
    const uint32_t dataAt = patAt + 4;
    const uint32_t tileBytes = uint32_t(tile * tile * 2);
    Be t;
    t.b = {'M', 'M', 0, 42};
    t.u32(ifdOff);
    t.u16(nEntries);
    t.entry(256, 4, 1, uint32_t(w));
    t.entry(257, 4, 1, uint32_t(h));
    t.entry(258, 3, 1, uint32_t(bits));
    t.entry(259, 3, 1, uint32_t(compression));
    t.entry(262, 3, 1, 32803);
    t.entry(277, 3, 1, 1);
    t.entry(322, 4, 1, uint32_t(tile));
    t.entry(323, 4, 1, uint32_t(tile));
    t.entry(324, 4, uint32_t(nTiles), offsetsAt);
    t.entry(325, 4, uint32_t(nTiles), countsAt);
    t.entry(33421, 3, 2, dimAt);          // 2 shorts fit inline: value field holds them
    t.entry(33422, 1, 4, patAt);
    t.entry(50717, 4, 1, 65535);
    t.entry(50728, 5, 3, 0);              // patched below
    t.u32(0);
    // The two inline-ish entries above need real inline bytes: rewrite them.
    // CFARepeatPatternDim entry is the 11th (index 10), CFAPattern the 12th, AsShotNeutral the 14th.
    auto patch32 = [&](size_t at, uint32_t v) { for (int i = 0; i < 4; ++i) t.b[at + i] = uint8_t(v >> (24 - 8 * i)); };
    const size_t entry0 = ifdOff + 2;
    patch32(entry0 + 12 * 10 + 8, (2u << 16) | 2u);
    patch32(entry0 + 12 * 11 + 8, 0x01020001u);     // GBRG bytes G B R G? (1,2,0,1)
    // AsShotNeutral points past the pixel data: three rationals appended after the tiles.
    const uint32_t neutralAt = dataAt + uint32_t(nTiles) * tileBytes;
    patch32(entry0 + 12 * 13 + 8, neutralAt);
    // Fix pattern bytes to (1,2,0,1).
    t.b[entry0 + 12 * 11 + 8 + 0] = 1; t.b[entry0 + 12 * 11 + 8 + 1] = 2; t.b[entry0 + 12 * 11 + 8 + 2] = 0; t.b[entry0 + 12 * 11 + 8 + 3] = 1;
    for (int i = 0; i < nTiles; ++i) t.u32(dataAt + uint32_t(i) * tileBytes);
    for (int i = 0; i < nTiles; ++i) t.u32(tileBytes);
    t.u32(0); t.u32(0);   // dimAt, patAt placeholders (unused: values inline)
    for (int ty = 0; ty < down; ++ty)
        for (int tx = 0; tx < across; ++tx)
            for (int y = 0; y < tile; ++y)
                for (int x = 0; x < tile; ++x) {
                    const int gx = tx * tile + x, gy = ty * tile + y;
                    t.u16(gx < w && gy < h ? px[size_t(gy) * w + gx] : uint16_t(0));
                }
    t.u32(667); t.u32(1000); t.u32(1); t.u32(1); t.u32(713); t.u32(1000);
    return t.b;
}

}  // namespace

TEST(Tiff, RoundTrip) {
    const auto px = testPixels(64, 48);
    const DngWriteSpec spec = roundTripSpec(px.data());
    const std::string path = tempPath("roundtrip.dng");
    ASSERT_TRUE(writeDng(path, spec).ok());

    DngHeader h;
    const Status st = readDngHeader(path, &h);
    ASSERT_TRUE(st.ok()) << st.message;
    EXPECT_EQ(h.width, 64);
    EXPECT_EQ(h.height, 48);
    EXPECT_EQ(h.bitsPerSample, 16);
    EXPECT_EQ(h.whiteLevel, 65535);
    EXPECT_TRUE(h.hasAsShotNeutral);
    ASSERT_TRUE(cfaFromPattern(h.cfaPattern).has_value());
    EXPECT_EQ(*cfaFromPattern(h.cfaPattern), Cfa::kGBRG);
    EXPECT_NEAR(h.asShotNeutral[0], 0.667f, 1e-6);
    EXPECT_NEAR(h.asShotNeutral[1], 1.0f, 1e-6);
    EXPECT_NEAR(h.asShotNeutral[2], 0.713f, 1e-6);
    ASSERT_TRUE(h.color.colorMatrix1 && h.color.colorMatrix2 && h.color.forwardMatrix1 && h.color.forwardMatrix2);
    for (int i = 0; i < 9; ++i) {
        EXPECT_NEAR((*h.color.colorMatrix1)[i], (*spec.color.colorMatrix1)[i], 1e-6);
        EXPECT_NEAR((*h.color.colorMatrix2)[i], (*spec.color.colorMatrix2)[i], 1e-6);
        EXPECT_NEAR((*h.color.forwardMatrix1)[i], (*spec.color.forwardMatrix1)[i], 1e-6);
        EXPECT_NEAR((*h.color.forwardMatrix2)[i], (*spec.color.forwardMatrix2)[i], 1e-6);
    }
    EXPECT_EQ(h.color.calibrationIlluminant1, 17);
    EXPECT_EQ(h.color.calibrationIlluminant2, 21);
    EXPECT_EQ(h.color.defaultCropOrigin, (std::array<int, 2>{8, 8}));
    EXPECT_EQ(h.color.defaultCropSize, (std::array<int, 2>{48, 32}));
    EXPECT_EQ(h.color.make, "Acme");
    EXPECT_EQ(h.color.model, "Cam 1");
    EXPECT_EQ(h.color.uniqueCameraModel, "Acme Cam 1");

    std::vector<uint16_t> back(64 * 48, 0xBEEF);
    ASSERT_TRUE(readDngPixels(path, h, back.data()).ok());
    EXPECT_EQ(back, px);
}

TEST(Tiff, BlackLevelRoundTrips) {
    const auto px = testPixels(64, 48);
    DngWriteSpec spec = roundTripSpec(px.data());
    spec.blackLevel = {64, 65, 66, 67};
    spec.whiteLevel = 1023;
    const std::string path = tempPath("black.dng");
    ASSERT_TRUE(writeDng(path, spec).ok());
    DngHeader h;
    ASSERT_TRUE(readDngHeader(path, &h).ok());
    ASSERT_EQ(h.blackLevel.size(), 4u);
    EXPECT_NEAR(h.blackLevel[0], 64, 1e-6);
    EXPECT_NEAR(h.blackLevel[3], 67, 1e-6);
    EXPECT_EQ(h.whiteLevel, 1023);

    spec.blackLevel = {};
    spec.whiteLevel = 1023 - 64;   // black-subtracted data: white = whiteLevel - black
    ASSERT_TRUE(writeDng(path, spec).ok());
    ASSERT_TRUE(readDngHeader(path, &h).ok());
    EXPECT_EQ(h.whiteLevel, 959);
    EXPECT_NEAR(h.blackLevel[0], 0, 1e-12);

    spec.blackLevel = {2000, 0, 0, 0};
    EXPECT_EQ(writeDng(path, spec).code, StatusCode::kInvalidInput);
}

TEST(Tiff, AsShotNeutralValidated) {
    const auto px = testPixels(64, 48);
    DngWriteSpec spec = roundTripSpec(px.data());
    const std::string path = tempPath("neutral.dng");
    ASSERT_TRUE(writeDng(path, spec).ok());
    DngHeader h;
    ASSERT_TRUE(readDngHeader(path, &h).ok());
    EXPECT_TRUE(h.hasAsShotNeutral);

    // Zero neutral is refused, naming the tag.
    spec.asShotNeutral = {0.f, 1.f, 0.7f};
    ASSERT_TRUE(writeDng(path, spec).ok());
    Status st = readDngHeader(path, &h);
    EXPECT_EQ(st.code, StatusCode::kInvalidInput);
    EXPECT_NE(st.message.find("AsShotNeutral"), std::string::npos);

    // Absent tag: no fake value. Patch the tag number of the entry so it is not recognised.
    spec.asShotNeutral = {0.667f, 1.f, 0.713f};
    ASSERT_TRUE(writeDng(path, spec).ok());
    std::vector<uint8_t> bytes = slurp(path);
    const uint32_t ifd = bytes[4] | (bytes[5] << 8) | (bytes[6] << 16) | (uint32_t(bytes[7]) << 24);
    const uint32_t n = bytes[ifd] | (bytes[ifd + 1] << 8);
    bool patched = false;
    for (uint32_t i = 0; i < n; ++i) {
        uint8_t* e = &bytes[ifd + 2 + 12 * i];
        if (e[0] == (50728 & 0xFF) && e[1] == (50728 >> 8)) { e[0] = 0x01; e[1] = 0xC0; patched = true; }
    }
    ASSERT_TRUE(patched);
    spit(path, bytes);
    ASSERT_TRUE(readDngHeader(path, &h).ok());
    EXPECT_FALSE(h.hasAsShotNeutral);

    // NaN neutral.
    spec.asShotNeutral = {std::nanf(""), 1.f, 0.7f};
    ASSERT_TRUE(writeDng(path, spec).ok());
    EXPECT_EQ(readDngHeader(path, &h).code, StatusCode::kInvalidInput);
}

TEST(Tiff, WriterWithGainMapsRoundTrips) {
    const auto px = testPixels(64, 48);
    DngWriteSpec spec = roundTripSpec(px.data());
    for (int p = 0; p < 4; ++p) spec.gainMaps.push_back({p / 2, p % 2, 2, 2, {1.f, 1.1f, 1.2f, 1.3f}});
    const std::string path = tempPath("gain.dng");
    ASSERT_TRUE(writeDng(path, spec).ok());
    DngHeader h;
    ASSERT_TRUE(readDngHeader(path, &h).ok());
    std::vector<uint16_t> back(64 * 48);
    ASSERT_TRUE(readDngPixels(path, h, back.data()).ok());
    EXPECT_EQ(back, px);
}

TEST(Tiff, BigEndianTiledFile) {
    const int w = 70, h = 40, tile = 32;   // partial tiles on the right and bottom
    const auto px = testPixels(w, h);
    const std::string path = tempPath("be_tiled.tif");
    spit(path, bigEndianTiled(w, h, tile, px));
    DngHeader hd;
    const Status st = readDngHeader(path, &hd);
    ASSERT_TRUE(st.ok()) << st.message;
    EXPECT_EQ(hd.width, w);
    EXPECT_EQ(hd.height, h);
    EXPECT_EQ(hd.cfaPattern, (std::array<uint8_t, 4>{1, 2, 0, 1}));
    EXPECT_NEAR(hd.asShotNeutral[0], 0.667f, 1e-6);
    std::vector<uint16_t> back(size_t(w) * h, 0);
    ASSERT_TRUE(readDngPixels(path, hd, back.data()).ok());
    EXPECT_EQ(back, px);
}

TEST(Tiff, RejectsCompressedOrEightBit) {
    const auto px = testPixels(32, 32);
    DngHeader hd;
    spit(tempPath("compressed.tif"), bigEndianTiled(32, 32, 32, px, 7, 16));
    Status st = readDngHeader(tempPath("compressed.tif"), &hd);
    EXPECT_EQ(st.code, StatusCode::kInvalidInput);
    EXPECT_NE(st.message.find("Compression"), std::string::npos) << st.message;

    spit(tempPath("eightbit.tif"), bigEndianTiled(32, 32, 32, px, 1, 8));
    st = readDngHeader(tempPath("eightbit.tif"), &hd);
    EXPECT_EQ(st.code, StatusCode::kInvalidInput);
    EXPECT_NE(st.message.find("BitsPerSample"), std::string::npos) << st.message;
}

TEST(Tiff, RejectsTruncatedAndCorruptFiles) {
    const auto px = testPixels(64, 48);
    const std::string path = tempPath("full.dng");
    ASSERT_TRUE(writeDng(path, roundTripSpec(px.data())).ok());
    const std::vector<uint8_t> full = slurp(path);
    DngHeader good;
    ASSERT_TRUE(readDngHeader(path, &good).ok());

    // Every truncation point: never crashes, always an error status for the pixels or the header.
    const std::string cut = tempPath("cut.dng");
    for (size_t len : {size_t(0), size_t(3), size_t(7), size_t(8), size_t(9), size_t(40), size_t(200), full.size() / 2, full.size() - 1}) {
        spit(cut, std::vector<uint8_t>(full.begin(), full.begin() + static_cast<std::ptrdiff_t>(len)));
        DngHeader h;
        std::vector<uint16_t> back(64 * 48);
        Status st = readDngHeader(cut, &h);
        if (st.ok()) st = readDngPixels(cut, h, back.data());
        EXPECT_EQ(st.code, StatusCode::kInvalidInput) << "length " << len;
        EXPECT_FALSE(st.message.empty());
    }

    // Header intact, strip data truncated: pixels refused.
    spit(cut, std::vector<uint8_t>(full.begin(), full.end() - 100));
    DngHeader h;
    std::vector<uint16_t> back(64 * 48);
    if (readDngHeader(cut, &h).ok()) EXPECT_EQ(readDngPixels(cut, h, back.data()).code, StatusCode::kInvalidInput);

    // Corrupt IFD offset pointing outside the file.
    std::vector<uint8_t> bad = full;
    bad[4] = 0xFF; bad[5] = 0xFF; bad[6] = 0xFF; bad[7] = 0xFF;
    spit(cut, bad);
    EXPECT_EQ(readDngHeader(cut, &h).code, StatusCode::kInvalidInput);

    // Missing file.
    EXPECT_EQ(readDngHeader(tempPath("does_not_exist.dng"), &h).code, StatusCode::kInvalidInput);

    // Header size mismatch.
    DngHeader wrong = good;
    wrong.width = 32;
    EXPECT_EQ(readDngPixels(path, wrong, back.data()).code, StatusCode::kInvalidInput);

    // Random single-byte corruption never crashes.
    for (size_t i = 0; i < full.size() && i < 700; i += 3) {
        std::vector<uint8_t> c = full;
        c[i] ^= 0xFF;
        spit(cut, c);
        DngHeader hh;
        Status st = readDngHeader(cut, &hh);
        if (st.ok()) readDngPixels(cut, hh, back.data());
    }
}

TEST(Tiff, CfaFromPattern) {
    EXPECT_EQ(cfaFromPattern({0, 1, 1, 2}), Cfa::kRGGB);
    EXPECT_EQ(cfaFromPattern({1, 0, 2, 1}), Cfa::kGRBG);
    EXPECT_EQ(cfaFromPattern({1, 2, 0, 1}), Cfa::kGBRG);
    EXPECT_EQ(cfaFromPattern({2, 1, 1, 0}), Cfa::kBGGR);
    EXPECT_FALSE(cfaFromPattern({0, 0, 0, 0}).has_value());
}

TEST(Tiff, GainMapOpcodeLayout) {
    const std::vector<GainMapPlane> planes = {{0, 0, 2, 2, {1.0f, 1.25f, 1.5f, 2.0f}}};
    const std::vector<uint8_t> b = encodeGainMapOpcodes(planes, 4096, 3072);
    ASSERT_EQ(b.size(), 112u);
    auto be32 = [&](size_t at) { return (uint32_t(b[at]) << 24) | (uint32_t(b[at + 1]) << 16) | (uint32_t(b[at + 2]) << 8) | b[at + 3]; };
    auto be64 = [&](size_t at) { return (uint64_t(be32(at)) << 32) | be32(at + 4); };
    EXPECT_EQ(be32(0), 1u);               // opcode count
    EXPECT_EQ(be32(4), 9u);               // GainMap
    EXPECT_EQ(be32(8), 0x01030000u);      // version 1.3.0.0
    EXPECT_EQ(be32(12), 0u);              // flags
    EXPECT_EQ(be32(16), 92u);             // parameter size
    EXPECT_EQ(be32(20), 0u);              // Top
    EXPECT_EQ(be32(24), 0u);              // Left
    EXPECT_EQ(be32(28), 3072u);           // Bottom
    EXPECT_EQ(be32(32), 4096u);           // Right
    EXPECT_EQ(be32(36), 0u);              // Plane
    EXPECT_EQ(be32(40), 1u);              // Planes
    EXPECT_EQ(be32(44), 2u);              // RowPitch
    EXPECT_EQ(be32(48), 2u);              // ColPitch
    EXPECT_EQ(be32(52), 2u);              // MapPointsV
    EXPECT_EQ(be32(56), 2u);              // MapPointsH
    auto asDouble = [&](size_t at) { const uint64_t v = be64(at); double d; std::memcpy(&d, &v, 8); return d; };
    EXPECT_DOUBLE_EQ(asDouble(60), 1.0);  // MapSpacingV
    EXPECT_DOUBLE_EQ(asDouble(68), 1.0);  // MapSpacingH
    EXPECT_DOUBLE_EQ(asDouble(76), 0.0);  // MapOriginV
    EXPECT_DOUBLE_EQ(asDouble(84), 0.0);  // MapOriginH
    EXPECT_EQ(be32(92), 1u);              // MapPlanes
    const float expect[4] = {1.0f, 1.25f, 1.5f, 2.0f};
    for (int i = 0; i < 4; ++i) {
        const uint32_t bits = be32(96 + 4 * size_t(i));
        float f; std::memcpy(&f, &bits, 4);
        EXPECT_EQ(f, expect[i]);
    }
}

TEST(RealData, DngHeader) {
    const char* env = std::getenv("EDGECAM_DATA");
    if (env == nullptr || env[0] == '\0') GTEST_SKIP() << "EDGECAM_DATA not set";
    const std::string path = std::string(env) + "/bursts/2026-12-11_21-59-36/frame_00.dng";
    if (!fs::exists(path)) GTEST_SKIP() << "missing " << path;

    DngHeader h;
    const Status st = readDngHeader(path, &h);
    ASSERT_TRUE(st.ok()) << st.message;
    EXPECT_EQ(h.width, 4096);
    EXPECT_EQ(h.height, 3072);
    EXPECT_EQ(h.bitsPerSample, 16);
    ASSERT_TRUE(cfaFromPattern(h.cfaPattern).has_value());
    EXPECT_EQ(*cfaFromPattern(h.cfaPattern), Cfa::kGBRG);
    EXPECT_EQ(h.whiteLevel, 1023);
    EXPECT_NEAR(h.asShotNeutral[0], 0.6670, 1e-3);
    EXPECT_NEAR(h.asShotNeutral[1], 1.0, 1e-3);
    EXPECT_NEAR(h.asShotNeutral[2], 0.7129, 1e-3);
    EXPECT_EQ(h.color.defaultCropSize, (std::array<int, 2>{4080, 3056}));
    ASSERT_TRUE(h.color.forwardMatrix1.has_value());
    EXPECT_NEAR((*h.color.forwardMatrix1)[0], 70.0 / 128.0, 1e-6);
    EXPECT_EQ(h.blackLevel.size(), 4u);

    std::vector<uint16_t> px(size_t(h.width) * h.height);
    ASSERT_TRUE(readDngPixels(path, h, px.data()).ok());
    double sum = 0;
    for (uint16_t v : px) sum += v;
    // python: read_dng(frame_00.dng).mean()
    EXPECT_NEAR(sum / double(px.size()), 69.96691497166951, 1e-6);
}
