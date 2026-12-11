// Finish driver (spec 6.6). Linear part: steps 1 to 5 (normalise, shading, white balance, demosaic, colour).
#pragma once

#include <string>

#include "colour.h"
#include "edgecam/calibration.h"
#include "edgecam/pipeline.h"
#include "memory.h"

namespace edgecam {

/** Whether the finish applies the calibration's shading gain map, and why (M1 spec 6.4; reported in report.json). */
struct ShadingDecision {
    bool apply = false;
    std::string reason;   // "raw not shaded: gain map applied", "raw already shaded", "shading inconclusive",
                          // "shading skipped", "no calibration"
};

/** Applies the gain map only when cal->shading.status == "measured" and rawShadingApplied is false. A measured map with
 *  rawShadingApplied unknown (null) is not applied: "shading inconclusive". */
ShadingDecision shadingFor(const Calibration* cal);

Status finishLinear(const Image<float>& merged, const FrameMetadata& ref, Cfa cfa, const ColourSetup& colour,
                    const Calibration* cal, const ShadingDecision& shading, const FinishParams& params, Image<float>* rgb);

}  // namespace edgecam
