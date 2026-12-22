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

/** A frame's part in an HDR bracket (M3): the underexposed base frames that are merged, and at most one long frame. */
enum class FrameRole { kBase, kLong };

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
    FrameRole role = FrameRole::kBase;                      // burst.json "bracketRole"; absent means base
    std::optional<double> fNumber;                          // M4: the DNG's FNumber (loadBurstFolder; burst.json
                                                            // "lensAperture" when the DNG has none), or "lensAperture"
                                                            // (burstInputFromManifest); empty when absent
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
                                                            // 0 = frames.size(). Reported as burst.framesAvailable.
                                                            // Base frames only (a long frame is not counted)
    int64_t shutterTimestampNs = 0;                         // sensor time of the shutter press; 0 = none: the first
                                                            // maxFrames base frames and the reference among the first 3
};

struct AlignParams { int searchRadiusCoarse = 4; int searchRadiusFine = 2; };
struct MergeParams { double temporalStrength = 8.0; double spatialStrength = 1.0; };
struct WhiteBalanceParams {
    std::string mode = "hal";
    double blend = 0.5, minkowskiP = 4.0, retainCast = 0.1;
    double minSignal = 0.002, maxSignal = 0.9, minBlockFraction = 0.01;
};
struct NightToneParams {
    bool enabled = false;
    std::optional<double> key;
    double keyBright = 0.18, keyDark = 0.10, evBright = 6, evDark = 0;
    double blackPercentile = 0.005, blackMax = 0.02;
    double chromaSigma = 2, shadowSatMin = 0.6, shadowKnee = 0.08;
};
struct FinishParams {
    std::optional<double> brightness;                       // empty = auto (section 6.6 step 6)
    double maxAutoGain = 8.0, compression = 4.0, contrast = 0.2, sharpenAmount = 0.3, sharpenSigma = 1.0, shadingStrength = 1.0;
    WhiteBalanceParams whiteBalance;
    std::string brightnessRule = "median";
    NightToneParams night;
};
/** Fusion of the long frame (M3 spec 6.3). Valid: 0 < clipFraction <= 1, motionSigma > 0, ratioTolerance >= 0,
 *  minRatio > 1 (validateModeParams in params.h). */
struct BracketParams { bool enabled = true; double clipFraction = 0.9; double motionSigma = 3.0; double ratioTolerance = 0.1; double minRatio = 1.5; };
/** The Ultra HDR gain map (M3 spec 6.5). Valid: maxBoost > 1, downscale >= 1, epsilon > 0. */
struct GainMapParams { bool enabled = true; double maxBoost = 4.0; int downscale = 4; double epsilon = 1.0 / 64; };
/** How the reference frame is chosen (M4 spec 5.1). kAuto: M2/M3 ("first3" or "nearestShutter3"); kSharpestAll: the
 *  sharpest kept base frame by noise-corrected sharpness (M4 spec 6.4). JSON "auto" | "sharpestAll". */
enum class ReferenceRule { kAuto, kSharpestAll };
/** Blur rescue (M4 spec 6.4): per-frame sharpness relative to the sharpest frame; frames below rejectBelow are rejected,
 *  those between rejectBelow and fullAbove down-weighted; at least min(minFrames, N) frames are kept (weight at least
 *  floorWeight); skipped when the sharpest frame's corrected energy is below minDetailRatio times its noise.
 *  Valid: 0 <= rejectBelow < 1, rejectBelow < fullAbove <= 1, minFrames >= 1, 0 < floorWeight <= 1,
 *  minDetailRatio >= 0 (all finite; validateModeParams in params.h). */
struct BlurRescueParams { bool enabled = false; double rejectBelow = 0.5; double fullAbove = 0.8; int minFrames = 3;
                          double floorWeight = 0.2; double minDetailRatio = 0.5; };
struct ModeParams {
    int maxFrames = 15;                                     // base frames; a long frame is not counted
    size_t memoryBudgetBytes = size_t(1288490189);          // 1.2 GiB
    AlignParams align; MergeParams merge; FinishParams finish;
    bool produceLinear = true, produceFinished = true;
    BracketParams bracket; GainMapParams gainMap;
    ReferenceRule referenceRule = ReferenceRule::kAuto;     // M4
    std::string reconstruction = "standard";                // standard, superRes2x or astro
    BlurRescueParams blurRescue;                            // M4
};

struct LinearOutput {                                       // merged Bayer for the DNG
    int width = 0, height = 0;
    std::vector<uint16_t> pixels;                           // 0..65535, black 0
    std::optional<ShadingCalibration> appliedShading;       // set when the finish applied the gain map
};
struct FinishedOutput { int width = 0, height = 0; std::vector<uint8_t> rgb; };   // cropped, interleaved sRGB
struct GainMapOutput {                                      // Ultra HDR gain map (M3 spec 6.5)
    int width = 0, height = 0;
    std::vector<uint8_t> values;                            // row-major, one channel
    double ratioMin = 1, ratioMax = 4, gamma = 1, epsilonSdr = 1.0 / 64, epsilonHdr = 1.0 / 64;
};

struct PipelineOutput {
    Status status;
    std::optional<LinearOutput> linear;
    std::optional<FinishedOutput> finished;
    std::optional<GainMapOutput> gainMap;                   // M3 spec 6.5: with gainMap.enabled and a finished image;
                                                            // the finished image's crop, not rotated
    std::string reportJson;                                 // section 6.8; present even on failure (with the error)
};

/** Takes ownership of the burst and its frames. Frames are base frames (merged) or at most one long frame (M3).
 *  Frames without a manifestIndex get their position in burst.frames, before anything else.
 *  Base selection: of the N base frames, min(params.maxFrames, N) are used: the first ones when shutterTimestampNs is 0,
 *  else those nearest the shutter (absolute timestamp difference, ties to the earlier frame), in timestamp order. The rest
 *  are freed at once, before any work (the used frames are moved into an exactly-sized buffer; this copies them once
 *  when frames are dropped); a long frame is copied into a buffer of its own (the shared buffer is freed at once). The
 *  used base frames must agree in exposure and ISO within 1 % of the first of them; a long frame needs positive exposure
 *  and ISO (and so do the base frames), and its nominal ratio (t_l iso_l) / (t_b iso_b) must be at least
 *  params.bracket.minRatio (kInvalidInput). With params.bracket.enabled (M3 spec 6.3) the long frame is hot-pixel
 *  corrected at its own ISO and exposure, kept (tracked) through the base merge with the reference pyramid, and fused
 *  into the merged image by bracketMerge (bracket.h), then released; report "bracket" says how. With bracketing off it is
 *  freed at selection, not counted in the estimate, and the result equals the run of the base frames alone. The budget
 *  check uses estimatePeakBytes(W, H, base frames used, 1 if a long frame is fused else 0, params); with a long frame the
 *  refusal also says whether the run would fit with bracketing off. The reference is the sharpest of the reference
 *  candidates: the first min(3, used) base frames (report referenceRule "first3"), or with a shutter time the 3 used
 *  base frames nearest it ("nearestShutter3"). M4 (spec 6.4, 6.5): with params.blurRescue.enabled or referenceRule
 *  kSharpestAll, every used base frame's noise-corrected sharpness is measured after hot pixels (report "blurRescue",
 *  timingsMs.sharpness); with the rescue on, rejected frames are dropped before alignment (framesMerged counts the
 *  rest) and the kept ones merged with their weights; kSharpestAll takes the sharpest kept frame as the reference
 *  (report referenceRule "sharpestAll"; raw band energy only when the scene detail is below noise), and under kAuto
 *  the candidates are taken from the kept frames. The used frames are corrected in place and released after the merge. calibration may be null
 *  (uncalibrated, D12); every reference candidate then needs a halNoiseProfile (with params.blurRescue.enabled or
 *  referenceRule kSharpestAll, M4 ruling N5: every used base frame), since the check runs before the
 *  reference is chosen, and so does a long frame that is fused (its noise comes from its own profile).
 *  Frames must have even sizes of at least 16x16 (one L0 tile), else kInvalidInput. params.finish.shadingStrength must
 *  be finite and >= 0, and the M3 parameters valid (validateModeParams; kInvalidInput). The report's frame indices
 *  (framesUsed, referenceIndex, alignment[].frameIndex) are FrameMetadata::manifestIndex values, i.e. burst.json "frames"
 *  entries; framesUsed lists base frames only, and burst.framesAvailable counts base frames only. referenceRule is null
 *  in the report until the checks have decided it. Never throws. */
PipelineOutput runPipeline(BurstInput&& burst, const Calibration* calibration, const ModeParams& params);

/** Every refusal runPipeline makes before it consumes the burst, in its order, without consuming or changing it
 *  (M3 Task 5, ruling P1): frame count and size, pixel count, roles, base exposures, parameters, the long frame's ratio,
 *  calibration schema and identity, HAL noise profiles when uncalibrated, and the memory budget. Returns the status
 *  runPipeline would return for these checks (kOk when they pass; runPipeline may still fail later, e.g. kInternal).
 *  Frames without a manifestIndex are named by their position, as runPipeline names them. When reportJson is not null it
 *  receives the report runPipeline would write for a refusal (with "error"), or for a pass the report so far (no
 *  "error"). Never throws (kInternal with an empty message if memory runs out). */
Status checkPipelineInput(const BurstInput& burst, const Calibration* calibration, const ModeParams& params,
                          std::string* reportJson = nullptr);

/** The spelling of a StatusCode in report.json error.code (spec 6.8, 9), shared by the library and pipeline-cli:
 *  "ok", "invalidInput", "unsupportedCalibrationSchema", "calibrationMismatch", "budgetExceeded", "internal". */
const char* statusCodeName(StatusCode code);

/** Peak tracked bytes for a burst of this size (section 8). Equals the overload below with longFrames = 0. */
size_t estimatePeakBytes(int width, int height, int frames, const ModeParams& params);

/** Peak tracked bytes per stage (M3 spec 6.4, M4 spec 6.8): a, align and merge (M2's stage A with baseFrames + longFrames
 *  frames); b, finish (M2's stage B plus the gain map when params.gainMap.enabled); c, bracket fusion (0 when longFrames
 *  is 0 or params.bracket.enabled is false); r, sharpness (M4): the frames 2 (baseFrames + longFrames) P plus the grey
 *  and band images 2 P (P = width x height) when params.blurRescue.enabled or params.referenceRule is kSharpestAll,
 *  else 0. */
struct PeakStages { size_t a = 0, b = 0, c = 0, r = 0; };
PeakStages estimatePeakStages(int width, int height, int baseFrames, int longFrames, const ModeParams& params);
/** The maximum of estimatePeakStages. */
size_t estimatePeakBytes(int width, int height, int baseFrames, int longFrames, const ModeParams& params);

}  // namespace edgecam
