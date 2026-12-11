// Noise-corrected sharpness, the blur rescue decision and the sharpestAll reference rule (M4 spec 6.4).
#pragma once

#include <string>
#include <vector>

#include "edgecam/pipeline.h"
#include "memory.h"
#include "noise_model.h"

namespace edgecam {

/** One base frame's sharpness. index is the frame's manifest index (FrameMetadata::manifestIndex, or its position in
 *  burst.frames when that is -1; ruling N21). energy, noise and corrected are in DN^2 of the grey image. */
struct FrameSharpness { int index = 0; double energy = 0, noise = 0, corrected = 0, relative = 0, weight = 1; bool rejected = false; };
/** frames in the order given to decideBlurRescue (positions, not manifest indices); applied false with skippedReason
 *  when the rescue was skipped (every weight 1, none rejected). */
struct BlurDecision { std::vector<FrameSharpness> frames; bool applied = false; std::string skippedReason; };

/** Spec 6.4 steps 1 to 5 for burst.frames[frame] (a position): the grey image g (hl_quad_grey_f32) and the band
 *  b = g - K * g (hl_band_energy), two tracked float images of W/2 x H/2 released before returning;
 *  energy = mean(b^2) over the central half of g (u in [gw/4, gw/4 + gw/2), v likewise, gw = W/2 = the grey width);
 *  noise = 0.79351806640625 x correlationFactor x sum_p (a_p s_p + b_p + dark_p) / 16, s_p the mean of CFA position p
 *  minus its black over the quads of that region, a, b, dark from noise (pixelVariance); corrected = max(energy - noise, 0).
 *  relative, weight and rejected keep their defaults. kInvalidInput for a null out, a frame outside burst.frames, a size
 *  not even or under 16x16, a pixel count that does not match, or a correlationFactor not finite and > 0;
 *  kBudgetExceeded when the images do not fit budget; kInternal if Halide fails. out is written only on success. */
Status measureSharpness(const BurstInput& burst, int frame, const PlaneNoise& noise, double correlationFactor,
                        MemoryBudget& budget, FrameSharpness* out);

/** Spec 6.4 decision on frames (energy, noise and corrected set):
 *  1. If the largest corrected (the earliest frame on ties) is below params.minDetailRatio times that frame's noise, or
 *     is not positive: applied = false, skippedReason "scene detail below noise", every weight 1, none rejected
 *     (relative is still corrected / max when max > 0). An empty list: applied = false, skippedReason "no frames".
 *  2. relative = corrected / max corrected; weight = clamp((relative - rejectBelow) / (fullAbove - rejectBelow), 0, 1);
 *     rejected = weight == 0.
 *  3. If fewer than min(minFrames, N) frames have weight > 0, the min(minFrames, N) frames with the largest corrected
 *     (ties to the earlier frame) are kept: those with weight 0 get floorWeight and rejected = false.
 *  params are assumed valid (validateModeParams). */
BlurDecision decideBlurRescue(std::vector<FrameSharpness> frames, const BlurRescueParams& params);

/** The reference under ReferenceRule::kSharpestAll (spec 6.4 step 4): among the frames not rejected, the largest
 *  corrected when decision.applied, else the largest energy; ties to the earliest. Returns the position in
 *  decision.frames (not FrameSharpness::index); -1 when every frame is rejected or there are none. */
int sharpestReference(const BlurDecision& decision);

}  // namespace edgecam
