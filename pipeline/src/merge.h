// Robust frequency-domain merge (spec section 6.5): pairwise temporal Wiener shrinkage towards the reference on
// overlapping 16x16 tiles of each Bayer plane, a spatial Wiener step, and overlap-add.
#pragma once

#include <vector>

#include "align.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "noise_model.h"

namespace edgecam {

/** Merges every frame of burst into *out (W x H float, DN above each frame's black, Bayer layout of the input).
 *
 *  frameWeights (M4 spec 6.5): one weight w_n per frame of burst; frame n's temporal strength is
 *  c_n = temporalStrength x w_n in both the spectral and the tile-mean shrinkage (ruling N2). Weights of 1 are M2
 *  exactly; a smaller weight pulls the frame towards the reference; the reference's weight is unused. Each must be
 *  finite and >= 0 (ruling N22).
 *
 *  fields[n] is frame n's alignment on the L0 grid (alignFrame or zeroField; fields[refIndex] is ignored, the reference
 *  has offset 0). Every field has the same grid; tiles the merge needs beyond that grid (a plane size that is not a
 *  multiple of 8) use the nearest grid tile's offset.
 *
 *  Per tile and plane (spec 6.5), with one addition, the tile mean: each frame's 16x16 patch has its own mean removed
 *  before the window, exactly as M1's noise shape is measured (M1 spec 6.5), so bin j of noise.shape describes the
 *  same coefficients here as in the calibration. The means are merged separately with the same pairwise rule,
 *  noise variance sigma^2 shape[0] / 256 (the variance of a 256-pixel mean, scaled by the lowest bin), and added back
 *  under the window. The windowed patches, means included, sum back to each frame exactly, so a single frame or
 *  identical frames give the reference back.
 *
 *  out must be allocated by the caller as burst.width x burst.height x 1. kInvalidInput for odd or empty sizes, a
 *  frame count or pixel count that does not match, a refIndex outside the frames, a field count other than the frame
 *  count or fields of differing or inconsistent grids, negative or non-finite strengths, a frameWeights size other
 *  than the frame count or a weight not finite and >= 0, or a missing or mis-sized out; kInternal if the Halide stage
 *  fails. */
Status mergeFrames(const BurstInput& burst, const std::vector<AlignmentField>& fields, int refIndex,
                   const PlaneNoise& noise, const MergeParams& params, const std::vector<float>& frameWeights,
                   Image<float>* out);

}  // namespace edgecam
