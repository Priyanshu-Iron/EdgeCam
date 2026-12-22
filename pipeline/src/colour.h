// White balance and the camera-to-linear-sRGB matrix of the finish (spec 6.6 steps 3 and 5, decision D10).
#pragma once

#include <array>
#include <string>

#include "edgecam/pipeline.h"

namespace edgecam {

int cfaColour(Cfa cfa, int position);  // RGB index of a Bayer position

struct ColourSetup {
    std::array<float, 4> wbPerPosition{};   // white balance gain per CFA position (green gain 1)
    std::array<float, 9> ccm{};             // row-major, white-balanced camera RGB to linear sRGB
    std::string source;                     // "colorTransform" or "dng-forward-matrix"
};

void applyWhiteBalanceGains(const std::array<double, 3>& gains, Cfa cfa, ColourSetup* setup);

/** White balance from ref.neutral: gain_c = neutral_G / neutral_c, laid out by cfa in CFA position order. Matrix: the
 *  frame's colorTransform when present, else the DNG fallback of D10 (ForwardMatrix1/2 weighted by the neutral's
 *  correlated colour temperature, then XYZ (D50) to linear sRGB). kInvalidInput for a neutral that is not finite and
 *  positive, "no colour matrix" when neither route is available, or an unsupported calibration illuminant. */
Status colourFor(const FrameMetadata& ref, const DngColorInfo& dng, Cfa cfa, ColourSetup* out);

}  // namespace edgecam
