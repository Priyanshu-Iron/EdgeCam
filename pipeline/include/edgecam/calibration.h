#pragma once

// Reader for the EdgeCam calibration store, schema version 1 (M1 spec section 6).
// The store is shared with tools/edgecam_tools/calib_store.py (writer and validator)
// and the Kotlin CalibrationStore; testdata/calibration_v1/0 is the shared fixture.

#include <array>
#include <cstdint>
#include <optional>
#include <string>
#include <utility>
#include <vector>

namespace edgecam {

constexpr int kCalibrationSchemaVersion = 1;

enum class CalibrationError { kNone, kNotFound, kMalformed, kUnsupportedSchema, kMissingFile, kBadBinary };

/** Noise fit for one ISO. Per-channel arrays are in CFA position order (0,0), (0,1), (1,0), (1,1). */
struct NoiseIsoEntry {
    int iso = 0;
    int64_t exposureNs = 0;
    std::array<double, 4> a{}, b{};
    std::array<double, 2> signalRangeDn{};
    int points = 0;
    double fitRmsRelative = 0;
    std::string fitQuality;
    double spatialCorrelationFactor = 1;
    std::array<double, 8> noiseShape{};
    std::optional<double> halRatio;
};

struct DarkCurrentEntry {
    int iso = 0;
    std::vector<int64_t> exposuresNs;
    std::vector<std::array<double, 4>> varianceDn2, meanOffsetDn;
};

struct HotPixel { uint16_t x = 0, y = 0; float offsetDn100 = 0, rateDnPerS100 = 0; };

struct ShadingCalibration {
    std::string status;                       // "measured", "skipped", "inconclusive"
    std::string reason;                       // empty when null
    std::optional<bool> rawShadingApplied;
    int gridWidth = 0, gridHeight = 0;
    std::vector<float> gains;                 // gridHeight * gridWidth * 4, index ((gy * gridWidth) + gx) * 4 + p; empty unless measured
};

struct SensorInfo { int width = 0, height = 0; std::string cfa; int whiteLevel = 0; std::array<double, 4> blackLevel{}; };

struct Calibration {
    int schemaVersion = 0;
    std::string cameraId, createdAt, source, model, buildFingerprint;
    SensorInfo sensor;
    std::vector<NoiseIsoEntry> noise;         // ascending ISO, non-empty
    std::vector<DarkCurrentEntry> darkCurrent;
    std::string hotPixelStatus;
    std::vector<HotPixel> hotPixels;          // sorted by (y, x)
    double hotPixelDetectionSigma = 8;
    ShadingCalibration shading;
    std::string halHotPixelVerdict;
    std::vector<std::pair<std::string, std::string>> skipped;   // (item, reason)
};

struct CalibrationLoad {
    CalibrationError error = CalibrationError::kNone;
    std::string message;                      // names the key or file; for kUnsupportedSchema: "calibration schema 2 is not supported (expected 1)"
    std::optional<Calibration> calibration;   // set only when error == kNone
};

/** cameraDir holds calibration.json and its binaries. Never throws. */
CalibrationLoad loadCalibration(const std::string& cameraDir);

}  // namespace edgecam
