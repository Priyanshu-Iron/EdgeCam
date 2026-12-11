#pragma once

// The JNI-free job object behind libedgecam_jni (M3 spec 5.2, D11): prepare copies the frames, run processes them, and
// the results are read as JSON or copied into caller buffers. No JNI types here, so the host tests drive it directly.
// No function here throws.

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "edgecam/output.h"
#include "edgecam/pipeline.h"

namespace edgecam::bridge {

/** One job: owns the prepared BurstInput (until a run consumes it), the PipelineOutput, the rotated RGBA image and gain
 *  map, the metadata needed for the linear DNG, and the timings. Jobs share no state. Use it only through the functions
 *  below (the members are visible so that std::unique_ptr<Job> can delete it). */
struct Job {
    Status status;                        // prepare's, then the last run's
    bool prepared = false;                // prepare succeeded: burst holds the frames until a run consumes them
    bool consumed = false;                // runPipeline took the burst
    BurstInput burst;
    BurstInput metadata;                  // the burst without pixels, kept for writeLinearDng after the run
    PipelineOutput output;                // finished and gainMap are moved out into rgba and gainMap after rotation
    RgbaImage rgba;
    GainMapOutput gainMap;
    bool hasGainMap = false;
    int rotationDegrees = 0;
    int referenceManifestIndex = -1;      // report referenceIndex of the last successful run
    std::string reportJson;               // "" = none
    double prepareMs = 0, pipelineMs = 0, rotateMs = 0;
};

/** "EdgeCam pipeline <version>" (report.json pipelineVersion). */
std::string version();

/** manifestJson is a burst.json document (burstInputFromManifest), colorJson the reference DNG's colour info
 *  (dngColorInfoFromJson). frames holds one pointer per manifest frame, in manifest order, each to frameBytes bytes of
 *  little-endian uint16 without row padding; frameBytes must be width * height * 2 ("frame size <n> bytes, expected
 *  <m>"). Every frame is copied before this returns; no pointer is kept. shutterNs: BurstInput::shutterTimestampNs.
 *  A failed prepare still returns a Job whose resultJson carries the error (kInvalidInput); run on it does nothing.
 *  Returns null only if the Job itself cannot be allocated. */
std::unique_ptr<Job> prepareFromMemory(const std::string& manifestJson, const std::string& colorJson,
                                       const std::vector<const uint8_t*>& frames, size_t frameBytes, int64_t shutterNs);
/** As above with one size per frame (the JNI layer passes each direct buffer's capacity); the first frame whose size is
 *  not width * height * 2 is named: "frame size <n> bytes, expected <m> (frame <i>)". */
std::unique_ptr<Job> prepareFromMemory(const std::string& manifestJson, const std::string& colorJson,
                                       const std::vector<const uint8_t*>& frames, const std::vector<size_t>& frameBytes,
                                       int64_t shutterNs);
/** loadBurstFolder(folder, 64, ...): at most 64 base frames, every long frame. Errors as prepareFromMemory. */
std::unique_ptr<Job> prepareFromFolder(const std::string& folder, int64_t shutterNs);

/** Runs the pipeline. calibrationDir "" runs uncalibrated; otherwise loadCalibration(calibrationDir), and a load error
 *  becomes the status with the message prefixed "calibration: " (kUnsupportedCalibrationSchema for a schema error,
 *  kInvalidInput otherwise; spec D19, ruling P15). paramsJson ("" = "{}") goes through applyParamsJson onto the default
 *  ModeParams. rotationDegrees: 0, 90, 180 or 270 (clockwise), else kInvalidInput.
 *  Every refusal made before the pipeline consumes the burst (rotation, params, calibration load, checkPipelineInput:
 *  calibration identity, budget, parameters, roles) leaves the burst in the Job, so run may be called again, e.g. with
 *  fewer frames or uncalibrated (spec D20: reruns, not re-prepares); a refusal by checkPipelineInput carries its report.
 *  Once runPipeline has consumed the burst (success or a later failure), run does nothing further, as after a failed
 *  prepare. Each run clears the previous run's outputs first. On success the finished image is kept only as rotated
 *  RGBA and the gain map only rotated. */
void run(Job& job, const std::string& calibrationDir, const std::string& paramsJson, int rotationDegrees);

/** Spec 5.2:
 *  {"status": {"code", "message"}, "finished": {"width", "height"} | null, "gainMap": {"width", "height", "ratioMin",
 *   "ratioMax", "gamma", "epsilonSdr", "epsilonHdr"} | null, "linearAvailable", "rotationDegrees",
 *   "timingsMs": {"prepare", "pipeline", "rotate"}, "report": {...} | null}
 *  Sizes are after rotation. Valid after prepare (status only) and after run. */
std::string resultJson(const Job& job);
/** {"frames": n, "longFrames": n, "width", "height", "cfa": "RGGB" | "GRBG" | "GBRG" | "BGGR", "color": {...}} of the
 *  prepared burst (color as dngColorInfoToJson writes it), also after a run consumed it; all zero, "color" null, when
 *  prepare failed. */
std::string inputSummaryJson(const Job& job);
/** Copies the rotated RGBA image: rows of width * 4 bytes at a stride of rowBytes. false (nothing written) when there is
 *  no image, rowBytes < width * 4, or capacity < rowBytes * (height - 1) + width * 4. */
bool copyRgba(const Job& job, uint8_t* dst, size_t capacity, int rowBytes);
/** Copies the rotated gain map (one byte per value) as copyRgba does, with rows of width bytes. */
bool copyGainMap(const Job& job, uint8_t* dst, size_t capacity, int rowBytes);
/** Writes the merged Bayer image as a DNG (io.h writeLinearDng) with the reference frame of the run. "" on success, else
 *  the message (also when no linear image exists: before run, after a failed run, or with produceLinear false). */
std::string writeLinearDng(const Job& job, const std::string& path);

}  // namespace edgecam::bridge
