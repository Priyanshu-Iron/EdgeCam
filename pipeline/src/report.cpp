#include "report.h"

#include <nlohmann/json.hpp>

namespace edgecam {

using nlohmann::json;

const char* statusCodeName(StatusCode code) {
    switch (code) {
        case StatusCode::kOk: return "ok";
        case StatusCode::kInvalidInput: return "invalidInput";
        case StatusCode::kUnsupportedCalibrationSchema: return "unsupportedCalibrationSchema";
        case StatusCode::kCalibrationMismatch: return "calibrationMismatch";
        case StatusCode::kBudgetExceeded: return "budgetExceeded";
        case StatusCode::kInternal: return "internal";
    }
    return "internal";
}

namespace {

json build(const ReportData& r) {
    json j = json::object();
    j["pipelineVersion"] = kPipelineVersion;
    j["burst"] = {{"folder", r.folder},           {"cameraId", r.cameraId}, {"model", r.model},
                  {"buildFingerprint", r.buildFingerprint},
                  {"framesAvailable", r.framesAvailable}, {"framesUsed", r.framesUsed}, {"iso", r.iso},
                  {"exposureNs", r.exposureNs}};
    j["framesUsed"] = r.framesUsed;
    const auto& recon = r.reconstruction;
    if (recon.mode == "superRes2x")
        j["superRes"] = {{"zoom", 2}, {"diverseTileFraction", recon.diverseFraction}};
    if (recon.mode == "astro")
        j["astro"] = {{"starCandidates", recon.referenceStars}, {"registeredAlternates", recon.registered}};
    j["framesMerged"] = r.framesMerged;
    j["referenceIndex"] = r.referenceIndex ? json(*r.referenceIndex) : json(nullptr);
    j["referenceRule"] = r.referenceRule ? json(*r.referenceRule) : json(nullptr);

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
        if (r.hotPixelsCorrected && r.hotPixelsCorrectedLong) j["hotPixels"]["correctedLong"] = *r.hotPixelsCorrectedLong;
    }

    j["shading"] = r.shadingApplied ? json{{"applied", *r.shadingApplied}, {"reason", r.shadingReason}} : json(nullptr);

    if (r.whiteBalanceGains) {
        j["colour"] = {{"whiteBalanceGains", *r.whiteBalanceGains}, {"matrixSource", r.matrixSource}};
    } else {
        j["colour"] = nullptr;
    }
    if (r.whiteBalance) {
        const auto& wb = *r.whiteBalance;
        auto& entry = j["whiteBalance"];
        entry = {{"mode", r.whiteBalanceMode}, {"source", wb.source}, {"halNeutral", wb.halNeutral}, {"gains", wb.gains}};
        if (r.whiteBalanceMode == "night") {
            entry["sogNeutral"] = wb.sogNeutral;
            entry["finalNeutral"] = wb.finalNeutral;
            entry["blockFraction"] = wb.blockFraction;
            entry["angleDeg"] = wb.angleDeg;
            entry["blendUsed"] = wb.blendUsed;
        }
    }
    j["night"] = {{"enabled", false}};
    if (r.night) {
        const auto& n = *r.night;
        j["night"] = {{"enabled", true}, {"ev", n.ev ? json(*n.ev) : json(nullptr)},
                      {"key", n.key}, {"keySource", n.keySource}, {"logAverage", n.logAverage},
                      {"brightnessGain", n.brightnessGain}, {"gainCapped", n.gainCapped}, {"blackFloor", n.blackFloor}};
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

    const BracketReport& b = r.bracket;
    if (!b.present) {
        j["bracket"] = {{"present", false}};
    } else {
        auto ifUsed = [&](json v) { return b.used ? v : json(nullptr); };
        j["bracket"] = {{"present", true},
                        {"used", b.used},
                        {"longIndex", b.longIndex},
                        {"nominalRatio", b.nominalRatio},
                        {"measuredRatio", b.used && b.measuredRatio ? json(*b.measuredRatio) : json(nullptr)},
                        {"ratioUsed", ifUsed(b.ratioUsed)},
                        {"ratioSource", ifUsed(b.ratioSource)},
                        {"longWeightFraction", ifUsed(b.longWeightFraction)},
                        {"clippedFraction", ifUsed(b.clippedFraction)},
                        {"motionRejectedFraction", ifUsed(b.motionRejectedFraction)},
                        {"seeded", ifUsed(b.seeded)},
                        {"realigned", ifUsed(b.realigned)},
                        {"alignPasses", ifUsed(b.alignPasses)},
                        {"converged", ifUsed(b.converged)}};
    }

    const BlurRescueReport& br = r.blurRescue;
    if (!br.requested) {
        j["blurRescue"] = {{"enabled", false}};
    } else {
        json frames = json::array();
        for (const BlurFrameReport& f : br.frames)
            frames.push_back({{"index", f.index},
                              {"energy", f.energy},
                              {"noise", f.noise},
                              {"corrected", f.corrected},
                              {"relative", f.relative},
                              {"weight", f.weight},
                              {"rejected", f.rejected}});
        const std::string reason = br.decided ? br.skippedReason : std::string("not reached");
        j["blurRescue"] = {{"enabled", br.enabled},
                           {"applied", br.decided && br.applied},
                           {"skippedReason", br.decided && br.applied ? json(nullptr) : json(reason)},
                           {"frames", std::move(frames)},
                           {"rejectedCount", br.rejectedCount},
                           {"framesMerged", br.framesMerged}};
    }

    const GainMapReport& g = r.gainMap;
    auto orNull = [](const auto& v) { return v ? json(*v) : json(nullptr); };
    j["gainMap"] = {{"enabled", g.enabled},
                    {"width", orNull(g.width)},
                    {"height", orNull(g.height)},
                    {"maxBoost", g.enabled ? json(g.maxBoost) : json(nullptr)},
                    {"fractionBoosted", orNull(g.fractionBoosted)}};

    const StageTimings& t = r.timingsMs;
    j["timingsMs"] = {{"hotPixels", t.hotPixels},       {"reference", t.reference}, {"align", t.align},
                      {"merge", t.merge},               {"finishLinear", t.finishLinear}, {"toneMap", t.toneMap},
                      {"finishOutput", t.finishOutput}, {"bracketAlign", t.bracketAlign},
                      {"bracketFuse", t.bracketFuse},   {"gainMap", t.gainMap},
                      {"sharpness", t.sharpness},       {"nightAdjust", t.nightAdjust},
                      {"total", t.total}};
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
        try {
            return kFallbackReport;
        } catch (...) {
            return {};
        }
    }
}

}  // namespace edgecam
