// Reference frame choice (spec section 6.3).
#pragma once

#include <cstdint>
#include <vector>

#include "memory.h"

namespace edgecam {

/** Mean of (g(u+1, v) - g(u, v))^2 + (g(u, v+1) - g(u, v))^2 over the central half of the grey image:
 *  u in [w/4, w/4 + max(w/2, 1)), v likewise, neighbours clamped to the image (they never leave it for w, h >= 2).
 *  0 for an empty image. */
double sharpness(const Image<uint16_t>& grey);

/** Index of the largest sharpness, the earliest on ties; -1 for an empty list. */
int chooseReference(const std::vector<double>& sharpnessOfFirstFrames);

}  // namespace edgecam
