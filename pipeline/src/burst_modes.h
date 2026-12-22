#pragma once

#include "align.h"
#include "colour.h"

namespace edgecam {

struct BurstStats {
    std::string mode;
    int referenceStars = 0, registered = 0;
    double diverseFraction = 0;
};

// Shift in raw pixels from reference to alternate. A quality of zero excludes this tile.
struct Shift { float x = 0, y = 0, quality = 1; };
Shift refineShift(const Image<uint16_t>& ref, const Image<uint16_t>& alt, int x, int y, int dx, int dy,
                  float noiseSigma);

Status superResolve(const BurstInput& burst, const std::vector<std::vector<Shift>>& flow,
                    const std::vector<float>& weights, const ColourSetup& colour, const ShadingCalibration* shading,
                    double strength, double span, Image<float>& rgb, BurstStats& stats);

Status stackSky(const BurstInput& burst, int reference, const PlaneNoise& noise, MemoryBudget& budget,
                Image<float>& merged, BurstStats& stats);

}  // namespace edgecam
