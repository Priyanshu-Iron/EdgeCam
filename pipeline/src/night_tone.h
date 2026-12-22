#pragma once

#include "edgecam/pipeline.h"
#include "memory.h"

namespace edgecam {

struct NightStats {
    std::optional<double> ev;
    std::string keySource;
    double key = 0, logAverage = 0, brightnessGain = 1, blackFloor = 0;
    bool gainCapped = false;
    std::vector<std::string> warnings;
};

std::optional<double> sceneEv(const FrameMetadata& ref, double medianY);
double nightKey(std::optional<double> ev, const NightToneParams& params);
double logAverage(const Image<float>& blockY, double delta = 1e-5);
double blackFloor(const Image<float>& blockY, double gain, const NightToneParams& params);
Status nightGain(const Image<float>& rgb, const FrameMetadata& ref, const FinishParams& params,
                 MemoryBudget& budget, NightStats* stats);
Status nightAdjust(const Image<float>& rgb, double gain, double floor, const NightToneParams& params,
                   MemoryBudget& budget, Image<float>* out);

}  // namespace edgecam
