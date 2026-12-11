#include "report.h"

#include <nlohmann/json.hpp>

namespace edgecam {

using nlohmann::json;

const char* statusCodeName(StatusCode code) {
    switch (code) {
        case StatusCode::kOk: return "kOk";
        case StatusCode::kInvalidInput: return "kInvalidInput";
        case StatusCode::kUnsupportedCalibrationSchema: return "kUnsupportedCalibrationSchema";
        case StatusCode::kCalibrationMismatch: return "kCalibrationMismatch";
        case StatusCode::kBudgetExceeded: return "kBudgetExceeded";
        case StatusCode::kInternal: return "kInternal";
    }
    return "kInternal";
}

namespace {

json build(const ReportData& r) {
    json j = json::object();
    j["pipelineVersion"] = kPipelineVersion;
    j["burst"] = {{"folder", r.folder},           {"cameraId", r.cameraId}, {"model", r.model},
                  {"framesAvailable", r.framesAvailable}, {"framesUsed", r.framesUsed}, {"iso", r.iso},
                  {"exposureNs", r.exposureNs}};
    j["framesUsed"] = r.framesUsed;
    j["framesMerged"] = r.framesMerged;
    j["referenceIndex"] = r.referenceIndex ? json(*r.referenceIndex) : json(nullptr);

    if (r.calibrated) {
        j["calibration"] = {{"source", r.calSource}, {"createdAt", r.calCreatedAt}, {"schemaVersion", r.calSchemaVersion},
                            {"warnings", r.calWarnings}};
    } else {
        j["calibration"] = "none";
    }

    if (r.noiseSource) {
        j["noiseModel"] = {{"source", *r.noiseSource}, {"isoUsed", r.isoUsed}, {"clamped", r.clamped}};
    } else {
        j["noiseModel"] = nullptr;
    }

    if (!r.calibrated) {
        j["hotPixels"] = "no calibration";
    } else {
        j["hotPixels"] = r.hotPixelsCorrected ? json{{"corrected", *r.hotPixelsCorrected}} : json(nullptr);
    }

    j["shading"] = r.shadingApplied ? json{{"applied", *r.shadingApplied}, {"reason", r.shadingReason}} : json(nullptr);

    if (r.whiteBalanceGains) {
        j["colour"] = {{"whiteBalanceGains", *r.whiteBalanceGains}, {"matrixSource", r.matrixSource}};
    } else {
        j["colour"] = nullptr;
    }
    j["brightnessGain"] = r.brightnessGain ? json(*r.brightnessGain) : json(nullptr);

    json align = json::array();
    for (const AlignmentReport& a : r.alignment) {
        align.push_back({{"frameIndex", a.frameIndex},
                         {"medianResidualRatio", a.medianResidualRatio},
                         {"p90ResidualRatio", a.p90ResidualRatio},
                         {"meanOffsetPx", a.meanOffsetPx},
                         {"maxOffsetPx", a.maxOffsetPx}});
    }
    j["alignment"] = std::move(align);

    const StageTimings& t = r.timingsMs;
    j["timingsMs"] = {{"hotPixels", t.hotPixels},       {"reference", t.reference}, {"align", t.align},
                      {"merge", t.merge},               {"finishLinear", t.finishLinear}, {"toneMap", t.toneMap},
                      {"finishOutput", t.finishOutput}, {"total", t.total}};
    j["trackedPeakBytes"] = r.trackedPeakBytes;
    j["estimatedPeakBytes"] = r.estimatedPeakBytes;
    j["ignored"] = {"shading_NN.bin HAL maps: scene-dependent", "DNG OpcodeList3 warp", "orientation"};
    j["warnings"] = r.warnings;
    if (r.error) j["error"] = {{"code", statusCodeName(r.error->code)}, {"message", r.error->message}};
    return j;
}

}  // namespace

std::string renderReport(const ReportData& r) {
    try {
        // Invalid UTF-8 (a folder name, a message) is replaced rather than thrown on.
        return build(r).dump(2, ' ', false, json::error_handler_t::replace);
    } catch (...) {
        return "{\"pipelineVersion\": \"" + std::string(kPipelineVersion) +
               "\", \"error\": {\"code\": \"kInternal\", \"message\": \"report could not be written\"}}";
    }
}

}  // namespace edgecam
