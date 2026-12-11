// Gain map driver (M3 spec 6.5): hl_gain_map on the finish's Y and 8-bit output.
#pragma once

#include "edgecam/pipeline.h"
#include "memory.h"

namespace edgecam {

/** The gain map of the finished image sdr (cropW x cropH = sdr.width x sdr.height). y is the finish's full-size linear
 *  luminance before the brightness gain (ruling P3: no cropped copy); the scene luminance of crop pixel (x, y) is
 *  gain x y(x + cropX, y + cropY). Size ceil(cropW / downscale) x ceil(cropH / downscale); ratioMin 1, ratioMax maxBoost,
 *  gamma 1, epsilonSdr = epsilonHdr = epsilon. The map's bytes are counted in budget while it is computed (kBudgetExceeded
 *  if they do not fit) and released before returning; out is written only on success. params must be valid
 *  (validateModeParams), gain finite and positive and the crop inside y (kInvalidInput). Ignores params.enabled. */
Status computeGainMap(const Image<float>& y, double gain, int cropX, int cropY, const FinishedOutput& sdr,
                      const GainMapParams& params, MemoryBudget& budget, GainMapOutput* out);

}  // namespace edgecam
