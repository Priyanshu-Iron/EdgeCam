// report.json (spec section 6.8): the data runPipeline collects and its JSON rendering.
#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "edgecam/pipeline.h"

namespace edgecam {

/** pipelineVersion in report.json and the DNG Software tag ("EdgeCam pipeline <version>"). */
inline constexpr const char* kPipelineVersion = "0.2.0";

struct AlignmentReport {
    int frameIndex = 0;
    double medianResidualRatio = 0, p90ResidualRatio = 0, meanOffsetPx = 0, maxOffsetPx = 0;
};

/** Wall times in milliseconds (std::chrono::steady_clock). A stage that did not run reports 0. toneMap is spec 6.6
 *  steps 6 to 10 (toneAndOutput); finishOutput is building the linear output (16-bit data and gain map). */
struct StageTimings {
    double hotPixels = 0, reference = 0, align = 0, merge = 0, finishLinear = 0, toneMap = 0, finishOutput = 0, total = 0;
};

/** Everything report.json says. Optional members are written as null until the stage that sets them has run. */
struct ReportData {
    // burst
    std::string folder, cameraId, model;
    int framesAvailable = 0;
    std::vector<int> framesUsed;          // indices into the burst's frames (timestamp order)
    int iso = 0;
    int64_t exposureNs = 0;

    std::optional<int> referenceIndex;
    int framesMerged = 0;

    // calibration: none when calibrated is false
    bool calibrated = false;
    std::string calSource, calCreatedAt;
    int calSchemaVersion = 0;
    std::vector<std::string> calWarnings;

    // noiseModel
    std::optional<std::string> noiseSource;
    int isoUsed = 0;
    bool clamped = false;

    std::optional<int> hotPixelsCorrected;   // empty with a calibration means not reached

    std::optional<bool> shadingApplied;
    std::string shadingReason;

    std::optional<std::array<float, 4>> whiteBalanceGains;   // CFA position order, green 1
    std::string matrixSource;
    std::optional<double> brightnessGain;

    std::vector<AlignmentReport> alignment;
    StageTimings timingsMs;
    size_t trackedPeakBytes = 0, estimatedPeakBytes = 0;
    std::vector<std::string> warnings;
    std::optional<Status> error;
};

/** "kOk", "kInvalidInput", ... (the StatusCode names). */
const char* statusCodeName(StatusCode code);

/** The spec 6.8 JSON. Never throws; on an internal failure returns a minimal JSON object with an error. */
std::string renderReport(const ReportData& r);

}  // namespace edgecam
