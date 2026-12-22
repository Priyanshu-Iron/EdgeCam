#pragma once

// ModeParams from JSON (M3 spec section 5.1; moved from pipeline-cli's --params). No function here throws.

#include <string>

#include "edgecam/pipeline.h"

namespace edgecam {

/** Merges a JSON object into params by field name, nested as in ModeParams ({"bracket": {"enabled": false}}); fields not
 *  named keep their values. finish.brightness may be null (auto). Errors are kInvalidInput and leave params unchanged:
 *  "unknown parameter <dotted.name>" for an unknown field, "<dotted.name>: expected ..." for a wrong type (integers must
 *  be non-negative), "not valid JSON", and any validateModeParams failure. */
Status applyParamsJson(const std::string& json, ModeParams* params);

/** Checks the M3 fields: bracket.clipFraction in (0, 1], bracket.motionSigma > 0, bracket.ratioTolerance >= 0,
 *  bracket.minRatio > 1, gainMap.maxBoost > 1, gainMap.downscale >= 1, gainMap.epsilon > 0; and the M4 fields:
 *  blurRescue.rejectBelow in [0, 1), blurRescue.fullAbove in (rejectBelow, 1] ("blurRescue.fullAbove must exceed
 *  rejectBelow"), blurRescue.minFrames >= 1, blurRescue.floorWeight in (0, 1], blurRescue.minDetailRatio >= 0 (all
 *  finite), referenceRule a known value. finish.whiteBalance accepts mode "hal" or "night", blend, retainCast and
 *  minBlockFraction in [0, 1], 0 <= minSignal < maxSignal <= 1, and finite minkowskiP >= 1. kInvalidInput naming the first field that fails. runPipeline applies it too.
 *  JSON names (M4): "referenceRule": "auto" | "sharpestAll" (anything else: "referenceRule must be auto or
 *  sharpestAll"), "blurRescue": {enabled, rejectBelow, fullAbove, minFrames, floorWeight, minDetailRatio}. */
Status validateModeParams(const ModeParams& params);

}  // namespace edgecam
