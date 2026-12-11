#pragma once

#include <cstdint>
#include <vector>

#include "edgecam/calibration.h"

namespace edgecam {

/** Replaces each listed pixel in every frame by the mean of the middle two of its 4 same-colour neighbours at distance 2.
 *  A neighbour outside the image is mirrored to the opposite neighbour (x - 2 -> x + 2, and so on), so it never
 *  reads the pixel itself. Neighbours are read from the uncorrected frame. Pixels outside the image are ignored.
 *  Returns the number of pixel positions corrected (per position, not per frame). */
int correctHotPixels(const std::vector<HotPixel>& hot, int width, int height, int frames, uint16_t* pixels);

}  // namespace edgecam
