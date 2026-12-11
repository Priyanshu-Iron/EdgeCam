#pragma once

// Output for the platform encoder (M3 spec 5.1, 6.5): the finished image rotated into RGBA, the gain map rotated with
// it, and the gain map value of one block.

#include <cstdint>
#include <vector>

#include "edgecam/pipeline.h"

namespace edgecam {

/** Row-major RGBA, 4 bytes per pixel in the order R, G, B, A (Bitmap ARGB_8888's copyPixelsFromBuffer order). */
struct RgbaImage { int width = 0, height = 0; std::vector<uint8_t> rgba; };

/** The finished image rotated clockwise by 0, 90, 180 or 270 degrees, A = 255. For an input W x H:
 *  90:  out(x, y) = in(y, H - 1 - x), H x W;  180: out(x, y) = in(W - 1 - x, H - 1 - y), W x H;
 *  270: out(x, y) = in(W - 1 - y, x), H x W.  Any other angle, or an image whose rgb is not W x H x 3, gives an empty
 *  image (0 x 0). */
RgbaImage toRotatedRgba(const FinishedOutput& image, int degreesClockwise);

/** The gain map rotated as toRotatedRgba rotates its image (same convention and sizes); the metadata is unchanged. Any
 *  other angle, or values not width x height, gives an empty map (0 x 0, no values, the metadata kept). */
GainMapOutput rotateGainMap(const GainMapOutput& map, int degreesClockwise);

/** Spec 6.5: round(255 log2(clamp((sceneL + e) / (sdrS + e), 1, maxBoost)) / log2(maxBoost)), rounding half away from
 *  zero, e = epsilon. sceneL is the block's mean of gain x Y (1 = SDR white), sdrS its displayed SDR luminance. */
uint8_t gainMapValue(double sceneL, double sdrS, double maxBoost, double epsilon);

}  // namespace edgecam
