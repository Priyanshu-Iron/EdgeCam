// Finish driver (spec 6.6). Linear part: steps 1 to 5 (normalise, shading, white balance, demosaic, colour).
// Tone part: steps 6 to 10 (brightness, exposure fusion, sRGB and global tone, sharpening, crop and quantisation).
#pragma once

#include <optional>
#include <string>

#include "colour.h"
#include "edgecam/calibration.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "night_tone.h"

namespace edgecam {

/** Whether the finish applies the calibration's shading gain map, and why (M1 spec 6.4; reported in report.json). */
struct ShadingDecision {
    bool apply = false;
    std::string reason;   // "raw not shaded: gain map applied", "raw already shaded", "shading inconclusive",
                          // "shading skipped", "no calibration"
};

/** Applies the gain map only when cal->shading.status == "measured" and rawShadingApplied is false. A measured map with
 *  rawShadingApplied unknown (null) is not applied: "shading inconclusive". */
ShadingDecision shadingFor(const Calibration* cal);

Status finishLinear(const Image<float>& merged, const FrameMetadata& ref, Cfa cfa, const ColourSetup& colour,
                    const Calibration* cal, const ShadingDecision& shading, const FinishParams& params, Image<float>* rgb);

/** Normalised taps through three sigma. Zero sigma gives a single unit tap. */
std::vector<float> gaussianKernel(double sigma);

/** Y = 0.2126 R + 0.7152 G + 0.0722 B in float, evaluated exactly as hl_fusion_inputs does (bit-identical; tested), so a
 *  gain from this Y equals one from the generator's Y. */
float linearLuma(float r, float g, float b);

/** Spec 6.6 step 6: 0.18 / median of the 8x8 block means of Y = 0.2126 R + 0.7152 G + 0.0722 B (whole blocks only; the
 *  whole image when it is smaller than one block), clamped to [1, maxAutoGain]. rgb is linear, (x, y, c). Y per pixel is
 *  linearLuma (float); block sums and the median are in double. */
double autoGain(const Image<float>& rgb, double maxAutoGain);

/** Spec 6.6 steps 6 to 10 on the linear RGB of finishLinear. Takes ownership of rgb (released before returning). The crop
 *  is dng.defaultCropOrigin/defaultCropSize (the whole image when the size is 0 x 0, as in a DNG without the tag).
 *  *gainUsed records the applied brightness before fusion, including any Night adjustment. Every working buffer is allocated through budget
 *  (kBudgetExceeded if one does not fit) and released before returning; out is only written on success. */
Status toneAndOutput(Image<float>&& rgb, const DngColorInfo& dng, const FinishParams& params, MemoryBudget& budget,
                     FinishedOutput* out, double* gainUsed);

/** What the toneAndOutput overload with gain map parameters returns. */
struct ToneOutput {
    std::optional<NightStats> night;
    double nightAdjustMs = 0;
    FinishedOutput finished;
    double gainUsed = 0;
    std::optional<GainMapOutput> gainMap;   // when gainMap.enabled (M3 spec 6.5)
    double gainMapMs = 0;                   // wall time of computeGainMap; 0 when disabled
};

/** The M2 toneAndOutput plus, when gainMap.enabled, the gain map (computeGainMap, gain_map.h) of the 8-bit output, from
 *  the full-size pre-gain Y with the gain used and the crop (ruling P4). It runs after hl_finish_output, once the linear
 *  RGB and the collapsed fusion are released, while Y and the 8-bit output are alive; the map's bytes are counted in the
 *  budget while it is computed. The 8-bit output is the same as without the gain map. out is only written on success.
 *  With Night enabled, ref supplies exposure metadata. The gain map uses adjusted luminance with unity gain.
 *  The M2 signature above disables gain maps and omits exposure metadata. */
Status toneAndOutput(Image<float>&& rgb, const DngColorInfo& dng, const FinishParams& params, const GainMapParams& gainMap,
                     MemoryBudget& budget, ToneOutput* out, const FrameMetadata& ref = {});

}  // namespace edgecam
