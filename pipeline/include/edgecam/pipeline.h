#pragma once

// Public API types of the EdgeCam merge pipeline (M2 spec section 5).

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "edgecam/calibration.h"

namespace edgecam {

enum class StatusCode { kOk, kInvalidInput, kUnsupportedCalibrationSchema, kCalibrationMismatch, kBudgetExceeded, kInternal };
struct Status {
    StatusCode code = StatusCode::kOk;
    std::string message;
    bool ok() const { return code == StatusCode::kOk; }
};

enum class Cfa { kRGGB, kGRBG, kGBRG, kBGGR };

struct FrameMetadata {
    int64_t timestampNs = 0, exposureNs = 0;
    int iso = 0;
    std::array<float, 4> blackLevel{};                      // dynamic black, CFA position order
    int whiteLevel = 0;
    std::optional<std::array<double, 8>> halNoiseProfile;   // (S, O) pairs, CFA position order
    std::array<float, 3> neutral{};                         // neutralPoint (AsShotNeutral), camera R, G, B
    std::optional<std::array<float, 9>> colorTransform;     // row-major, WB'd camera RGB to linear sRGB
    int manifestIndex = -1;                                 // index of this frame's entry in burst.json "frames"
                                                            // (loadBurstFolder); -1 = not from a folder: its position
};

struct DngColorInfo {                                       // from the reference frame's DNG
    std::optional<std::array<double, 9>> colorMatrix1, colorMatrix2, forwardMatrix1, forwardMatrix2;
    int calibrationIlluminant1 = 0, calibrationIlluminant2 = 0;
    std::array<int, 2> defaultCropOrigin{0, 0}, defaultCropSize{0, 0};   // (x, y), (width, height)
    std::string make, model, uniqueCameraModel;
};

struct BurstInput {
    std::string cameraId, model, buildFingerprint, sourceFolder;
    int width = 0, height = 0;
    Cfa cfa = Cfa::kRGGB;
    std::vector<uint16_t> pixels;                           // frames.size() * width * height, frame-major, row-major
    std::vector<FrameMetadata> frames;                      // timestamp order
    DngColorInfo color;
    int framesAvailable = 0;                                // usable frames in the source burst (complete, not dropped,
                                                            // with a file; set by loadBurstFolder, which may load fewer).
                                                            // 0 = frames.size(). Reported as burst.framesAvailable
};

struct AlignParams { int searchRadiusCoarse = 4; int searchRadiusFine = 2; };
struct MergeParams { double temporalStrength = 8.0; double spatialStrength = 1.0; };
struct FinishParams {
    std::optional<double> brightness;                       // empty = auto (section 6.6 step 6)
    double maxAutoGain = 8.0, compression = 4.0, contrast = 0.2, sharpenAmount = 0.3, sharpenSigma = 1.0, shadingStrength = 1.0;
};
struct ModeParams {
    int maxFrames = 15;
    size_t memoryBudgetBytes = size_t(1288490189);          // 1.2 GiB
    AlignParams align; MergeParams merge; FinishParams finish;
    bool produceLinear = true, produceFinished = true;
};

struct LinearOutput {                                       // merged Bayer for the DNG
    int width = 0, height = 0;
    std::vector<uint16_t> pixels;                           // 0..65535, black 0
    std::optional<ShadingCalibration> appliedShading;       // set when the finish applied the gain map
};
struct FinishedOutput { int width = 0, height = 0; std::vector<uint8_t> rgb; };   // cropped, interleaved sRGB

struct PipelineOutput {
    Status status;
    std::optional<LinearOutput> linear;
    std::optional<FinishedOutput> finished;
    std::string reportJson;                                 // section 6.8; present even on failure (with the error)
};

/** Takes ownership of the burst and its frames. Only the first min(params.maxFrames, frames.size()) frames are used; the
 *  rest are freed at once, before any work (the used frames are moved into an exactly-sized buffer; this copies them
 *  once when frames are dropped). The used frames are corrected in place and released after the merge. calibration may
 *  be null (uncalibrated, D12); every one of the first min(3, N) frames (the reference candidates) then needs a
 *  halNoiseProfile, since the check runs before the reference is chosen.
 *  Frames must have even sizes of at least 16x16 (one L0 tile), else kInvalidInput. params.finish.shadingStrength must
 *  be finite and >= 0 (kInvalidInput). The report's frame indices (framesUsed, referenceIndex, alignment[].frameIndex)
 *  are FrameMetadata::manifestIndex values, i.e. burst.json "frames" entries. Never throws. */
PipelineOutput runPipeline(BurstInput&& burst, const Calibration* calibration, const ModeParams& params);

/** The spelling of a StatusCode in report.json error.code (spec 6.8, 9), shared by the library and pipeline-cli:
 *  "ok", "invalidInput", "unsupportedCalibrationSchema", "calibrationMismatch", "budgetExceeded", "internal". */
const char* statusCodeName(StatusCode code);

/** Peak tracked bytes for a burst of this size (section 8). */
size_t estimatePeakBytes(int width, int height, int frames, const ModeParams& params);

}  // namespace edgecam
