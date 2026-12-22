#pragma once

#include "edgecam/pipeline.h"
#include "memory.h"

namespace edgecam {

struct NightWb {
    std::array<double, 3> halNeutral{}, sogNeutral{}, finalNeutral{}, gains{};
    double blockFraction = 0, angleDeg = 0, blendUsed = 0;
    std::string source;
    std::vector<std::string> warnings;
};

// Merged samples are already black-subtracted. HAL mode only records the camera gains.
NightWb nightWhiteBalance(const Image<float>& merged, Cfa cfa, double white, double black,
                          const std::array<float, 3>& neutral, const WhiteBalanceParams& params);

}  // namespace edgecam
