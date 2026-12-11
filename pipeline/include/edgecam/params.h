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
 *  bracket.minRatio > 1, gainMap.maxBoost > 1, gainMap.downscale >= 1, gainMap.epsilon > 0 (all finite). kInvalidInput
 *  naming the first field that fails. runPipeline applies it too. */
Status validateModeParams(const ModeParams& params);

}  // namespace edgecam
