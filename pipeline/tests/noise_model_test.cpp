#include "noise_model.h"

#include <gtest/gtest.h>

#include <cmath>
#include <filesystem>

#include "testdata.h"

using namespace edgecam;

namespace {

Calibration fixture() {
    const auto dir = std::filesystem::path(test::testdataDir()) / "calibration_v1" / "0";
    CalibrationLoad l = loadCalibration(dir.string());
    EXPECT_EQ(l.error, CalibrationError::kNone) << l.message;
    return *l.calibration;
}

FrameMetadata frame(int iso, int64_t exposureNs = 10'000'000) {
    FrameMetadata f;
    f.iso = iso; f.exposureNs = exposureNs; f.whiteLevel = 1023; f.blackLevel = {64, 64, 64, 64};
    return f;
}

PlaneNoise noise(const Calibration& c, int iso, int64_t exposureNs = 10'000'000) {
    PlaneNoise n;
    EXPECT_TRUE(noiseFor(&c, frame(iso, exposureNs), &n).ok());
    return n;
}

BurstInput burstFor(const Calibration& c) {
    BurstInput b;
    b.cameraId = c.cameraId; b.model = c.model; b.buildFingerprint = c.buildFingerprint;
    b.width = c.sensor.width; b.height = c.sensor.height; b.cfa = Cfa::kGBRG;
    b.frames.push_back(frame(100));
    return b;
}

}  // namespace

TEST(NoiseModel, ExactIso) {
    const PlaneNoise n = noise(fixture(), 1600);
    EXPECT_EQ(n.a, (std::array<double, 4>{1.6, 1.7, 1.8, 1.9}));
    EXPECT_EQ(n.b, (std::array<double, 4>{8.0, 8.1, 8.2, 8.3}));
    EXPECT_FALSE(n.clamped);
    EXPECT_EQ(n.isoUsed, 1600);
    EXPECT_EQ(n.source, "calibration");
}

TEST(NoiseModel, InterpolatesInLogIso) {
    const PlaneNoise n = noise(fixture(), 400);
    EXPECT_NEAR(n.a[0], 0.4, 1e-9);
    EXPECT_NEAR(n.b[0], 2.0, 1e-9);
    EXPECT_NEAR(n.shape[0], 1.2, 1e-9);
    EXPECT_NEAR(n.correlationFactor, 1.125, 1e-9);
    EXPECT_FALSE(n.clamped);
}

TEST(NoiseModel, ClampsOutsideRange) {
    const Calibration c = fixture();
    PlaneNoise hi = noise(c, 3200);
    EXPECT_TRUE(hi.clamped);
    EXPECT_EQ(hi.isoUsed, 1600);
    EXPECT_EQ(hi.a[0], 1.6);
    PlaneNoise lo = noise(c, 50);
    EXPECT_TRUE(lo.clamped);
    EXPECT_EQ(lo.isoUsed, 100);
    EXPECT_EQ(lo.a[0], 0.1);
    EXPECT_EQ(lo.b[3], 0.53);
}

TEST(NoiseModel, DarkCurrent) {
    const Calibration c = fixture();
    EXPECT_NEAR(noise(c, 1600, 1'000'000'000).dark[0], 2 * 0.99 / 1.99, 1e-9);
    EXPECT_EQ(noise(c, 1600, 10'000'000).dark[0], 0.0);
    EXPECT_NEAR(noise(c, 6400, 2'000'000'000).dark[0], 32.0, 1e-9);
    // Longer than the entry's span clamps to its longest exposure.
    EXPECT_NEAR(noise(c, 1600, 5'000'000'000).dark[0], 2.0, 1e-9);
}

TEST(NoiseModel, PixelVariance) {
    const PlaneNoise n = noise(fixture(), 1600, 2'000'000'000);
    EXPECT_NEAR(pixelVariance(n, 1, 100), 1.7 * 100 + 8.1 + 2.0, 1e-9);
    EXPECT_NEAR(pixelVariance(n, 1, -5), 8.1 + 2.0, 1e-9);
}

TEST(NoiseModel, HalConversion) {
    FrameMetadata f = frame(400);
    PlaneNoise n;
    EXPECT_EQ(noiseFor(nullptr, f, &n).code, StatusCode::kInvalidInput);
    EXPECT_EQ(noiseFor(nullptr, f, &n).message, "no calibration and no HAL noise profile");
    f.halNoiseProfile = std::array<double, 8>{1e-4, 1e-6, 1e-4, 1e-6, 1e-4, 1e-6, 1e-4, 1e-6};
    ASSERT_TRUE(noiseFor(nullptr, f, &n).ok());
    EXPECT_NEAR(n.a[0], 1e-4 * 959, 1e-12);
    EXPECT_NEAR(n.b[0], 1e-6 * 959.0 * 959.0, 1e-12);
    for (double s : n.shape) EXPECT_EQ(s, 1.0);
    EXPECT_EQ(n.correlationFactor, 1.0);
    EXPECT_EQ(n.source, "hal-noise-profile (uncalibrated)");
}

TEST(NoiseModel, IdentityChecks) {
    const Calibration c = fixture();
    BurstInput b = burstFor(c);
    std::vector<std::string> warnings;
    EXPECT_TRUE(checkCalibrationIdentity(c, b, &warnings).ok());
    EXPECT_EQ(warnings.size(), 0u);

    BurstInput cam = b; cam.cameraId = "2";
    Status s = checkCalibrationIdentity(c, cam, &warnings);
    EXPECT_EQ(s.code, StatusCode::kCalibrationMismatch);
    EXPECT_NE(s.message.find("cameraId"), std::string::npos);

    BurstInput wide = b; wide.width = 4096;
    s = checkCalibrationIdentity(c, wide, &warnings);
    EXPECT_EQ(s.code, StatusCode::kCalibrationMismatch);
    EXPECT_NE(s.message.find("sensor.width"), std::string::npos);

    BurstInput white = b; white.frames[0].whiteLevel = 4095;
    EXPECT_NE(checkCalibrationIdentity(c, white, nullptr).message.find("sensor.whiteLevel"), std::string::npos);
    BurstInput cfa = b; cfa.cfa = Cfa::kRGGB;
    EXPECT_NE(checkCalibrationIdentity(c, cfa, nullptr).message.find("sensor.cfa"), std::string::npos);

    BurstInput fp = b; fp.buildFingerprint = "other/build";
    warnings.clear();
    EXPECT_TRUE(checkCalibrationIdentity(c, fp, &warnings).ok());
    EXPECT_EQ(warnings.size(), 1u);
}

// noiseShape and spatialCorrelationFactor feed divisions in the merge (A = |D|^2 / (|D|^2 + c N)); a zero, negative or
// non-finite value would put A outside [0, 1]. They must be finite and > 0 in every ISO entry (kInvalidInput).
TEST(NoiseModel, RejectsBadShapeOrFactor) {
    const double nan = std::nan(""), inf = HUGE_VAL;
    for (double bad : {0.0, -1.0, nan, inf}) {
        Calibration c = fixture();
        c.noise.back().noiseShape[3] = bad;
        PlaneNoise n;
        const Status s = noiseFor(&c, frame(1600), &n);
        EXPECT_EQ(s.code, StatusCode::kInvalidInput) << bad;
        EXPECT_NE(s.message.find("noiseShape"), std::string::npos) << s.message;

        c = fixture();
        c.noise.front().spatialCorrelationFactor = bad;
        const Status f = noiseFor(&c, frame(1600), &n);
        EXPECT_EQ(f.code, StatusCode::kInvalidInput) << bad;
        EXPECT_NE(f.message.find("spatialCorrelationFactor"), std::string::npos) << f.message;
    }
}
