// report.json (spec section 6.8): the data runPipeline collects and its JSON rendering.
#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "edgecam/pipeline.h"
#include "night_wb.h"
#include "night_tone.h"
#include "burst_modes.h"

namespace edgecam {

#define EDGECAM_PIPELINE_VERSION "0.2.0"

/** pipelineVersion in report.json and the DNG Software tag ("EdgeCam pipeline <version>"). */
inline constexpr const char* kPipelineVersion = EDGECAM_PIPELINE_VERSION;

/** The report when the full one cannot be built (allocation failure): a compile-time literal. */
inline constexpr const char* kFallbackReport =
    "{\"pipelineVersion\": \"" EDGECAM_PIPELINE_VERSION "\", \"error\": {\"code\": \"internal\", "
    "\"message\": \"report could not be written\"}}";

struct AlignmentReport {
    int frameIndex = 0;
    double medianResidualRatio = 0, p90ResidualRatio = 0, meanOffsetPx = 0, maxOffsetPx = 0;
};

/** timingsMs: wall times in milliseconds (std::chrono::steady_clock); every key is always written, 0 for a stage that did
 *  not run. Folder loading is the CLI's and is not here.
 *  - hotPixels: noise at the burst ISO, active hot pixel list and in-place correction (spec 6.2).
 *  - reference: pyramids (grey) of the first min(3, N) frames and the sharpness choice (6.3).
 *  - align: pyramids of the other alternates, alignFrame and residual statistics for every alternate (6.4).
 *  - merge: allocation of the merged image and mergeFrames (or the one-frame copy), then release of the frames (6.5).
 *  - finishOutput: building the 16-bit linear output for the DNG (6.7); 0 when produceLinear is false. It does not
 *    include the 8-bit output, which is in toneMap.
 *  - finishLinear: spec 6.6 steps 1 to 5 (finishLinear).
 *  - toneMap: spec 6.6 steps 6 to 10 (toneAndOutput: brightness, exposure fusion, sRGB and global tone, sharpening,
 *    crop and 8-bit quantisation), excluding nightAdjust and gainMap.
 *  - bracketAlign: bracket fusion's normalise, pyramid and alignFrame of the long frame, every pass (M3 spec 6.3 step 6).
 *  - bracketFuse: bracket fusion's exposure ratio measurements (every pass; timed here, not in bracketAlign) and
 *    hl_bracket_fuse with its statistics. Both 0 when there is no long frame or bracketing is off.
 *  - gainMap: computeGainMap (M3 spec 6.5), inside toneAndOutput but not counted in toneMap; 0 when the gain map is
 *    disabled or no finished image is produced.
 *  - sharpness (M4): measureSharpness on every used base frame, the blur rescue decision, the sharpestAll choice and
 *    the compaction of rejected frames (M4 spec 6.4); 0 unless blurRescue.enabled or referenceRule is sharpestAll.
 *  - nightAdjust (M4): hl_night_adjust (M4 spec 6.7); 0 when disabled (ruling N6: always written).
 *  - total: the whole runPipeline call. */
struct StageTimings {
    double hotPixels = 0, reference = 0, align = 0, merge = 0, finishLinear = 0, toneMap = 0, finishOutput = 0, total = 0;
    double bracketAlign = 0, bracketFuse = 0, gainMap = 0;
    double sharpness = 0, nightAdjust = 0;
};

/** One base frame in report.json "blurRescue.frames" (M4 spec 5.1): index is the manifest index (ruling N21). */
struct BlurFrameReport {
    int index = 0;
    double energy = 0, noise = 0, corrected = 0, relative = 0, weight = 1;
    bool rejected = false;
};

/** report.json "blurRescue" (M4 spec 5.1, 6.4). Only {"enabled": false} unless requested (params.blurRescue.enabled or
 *  referenceRule sharpestAll: the sharpness stage applies). When requested: enabled (params.blurRescue.enabled),
 *  applied, skippedReason (null when applied; "disabled" when only sharpestAll ran; "not reached" when the run stopped
 *  before the decision), frames (every used base frame in burst order), rejectedCount and framesMerged (the frames
 *  merged, as the top-level framesMerged). */
struct BlurRescueReport {
    bool requested = false, enabled = false, decided = false, applied = false;
    std::string skippedReason;
    std::vector<BlurFrameReport> frames;
    int rejectedCount = 0, framesMerged = 0;
};

/** report.json "gainMap" (M3 spec 5.1): enabled is params.gainMap.enabled; maxBoost its value (null when disabled);
 *  width, height and fractionBoosted (blocks with a value above 0) are null until a gain map was produced. */
struct GainMapReport {
    bool enabled = false;
    double maxBoost = 0;
    std::optional<int> width, height;
    std::optional<double> fractionBoosted;
};

/** report.json "bracket" (M3 spec 5.1): only {"present": false} without a long frame. With one: longIndex (manifest
 *  index) and nominalRatio, and when fusion ran (used) its results; those are null when it did not. */
struct BracketReport {
    bool present = false, used = false;
    int longIndex = -1;
    double nominalRatio = 0;
    std::optional<double> measuredRatio;
    double ratioUsed = 0;
    std::string ratioSource;
    double longWeightFraction = 0, clippedFraction = 0, motionRejectedFraction = 0;
    bool seeded = false, realigned = false, converged = true;
    int alignPasses = 0;
};

/** Everything report.json says. Optional members are written as null until the stage that sets them has run. */
struct ReportData {
    BurstStats reconstruction;
    // burst
    std::string folder, cameraId, model, buildFingerprint;
    int framesAvailable = 0;              // base frames only (a long frame is not counted)
    std::vector<int> framesUsed;          // manifest indices (burst.json "frames" entries) of the frames used
    int iso = 0;
    int64_t exposureNs = 0;

    std::optional<int> referenceIndex;
    std::optional<std::string> referenceRule;   // "first3" or "nearestShutter3" (M3), "sharpestAll" (M4); null until decided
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

    std::optional<int> hotPixelsCorrected;   // base frames, positions; empty with a calibration means not reached
    std::optional<int> hotPixelsCorrectedLong;   // the fused long frame, positions (M3); written only when set

    std::optional<bool> shadingApplied;
    std::string shadingReason;

    std::optional<NightWb> whiteBalance;
    std::string whiteBalanceMode;
    std::optional<std::array<float, 4>> whiteBalanceGains;   // CFA position order, green 1
    std::string matrixSource;
    std::optional<NightStats> night;
    std::optional<double> brightnessGain;

    std::vector<AlignmentReport> alignment;
    BracketReport bracket;
    BlurRescueReport blurRescue;
    GainMapReport gainMap;
    StageTimings timingsMs;
    size_t trackedPeakBytes = 0, estimatedPeakBytes = 0;
    std::vector<std::string> warnings;
    std::optional<Status> error;
};

/** The spec 6.8 JSON. Never throws; on an internal failure returns a minimal JSON object with an error. */
std::string renderReport(const ReportData& r);

}  // namespace edgecam
