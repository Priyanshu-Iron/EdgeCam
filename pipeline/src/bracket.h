// Bracket fusion of the long frame (M3 spec 6.3 step 6): normalise, align, measure the exposure ratio, and fuse per
// pixel by inverse-variance weighting (Hasinoff, Durand and Freeman 2010; Granados et al. 2010) with a clip and a
// motion test. The fused result stays in base units (DN above the reference black), so the M2 finish is unchanged.
#pragma once

#include <cstddef>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "align.h"
#include "edgecam/pipeline.h"
#include "memory.h"
#include "noise_model.h"

namespace edgecam {

struct BracketStats {
    double nominalRatio = 0, ratioUsed = 0;
    std::optional<double> measuredRatio;
    size_t ratioSamples = 0;
    std::string ratioSource;                         // "measured" or "nominal"
    bool realigned = false;                          // re-normalised and re-aligned with a measured ratio
    int alignPasses = 0;                             // alignments run (1 + re-alignments, at most 4)
    double longWeightFraction = 0;                   // pixels with long weight w > 0.5
    double clippedFraction = 0;                      // quads whose long raw values reach the clip level
    double motionRejectedFraction = 0;               // unclipped quads with motion confidence c < 1
    std::vector<std::string> warnings;
    double alignMs = 0;                              // normalise + pyramid + align, every pass
    double fuseMs = 0;                               // ratio measurement(s) + hl_bracket_fuse
};

/** l'(x, y) = clamp(round((l - longBlack_p) / ratio + refBlack_p), 0, 65535), p the CFA position of (x, y), into *out
 *  (allocated here through budget, width x height). kInvalidInput for a null frame or out, a size below 2x2 or a ratio
 *  that is not finite and > 0; kBudgetExceeded when it does not fit (out left empty). */
Status normaliseLong(const uint16_t* longFrame, int width, int height, const FrameMetadata& longMeta,
                     const FrameMetadata& refMeta, double ratio, MemoryBudget& budget, Image<uint16_t>* out);

/** Median of l / m (mean of the middle two for an even count) over every 4th quad (quads (qx, qy) with qx and qy even)
 *  where m >= 0.02 (white - black) and the aligned l <= 0.8 (white - black), each in DN above its own frame's black of
 *  that CFA position (m: merged, refMeta; l: the long frame at the quad displaced by its L0 tile's offset, as
 *  hl_bracket_fuse reads it, longMeta). nullopt with fewer than 1000 samples (or a median that is not finite and > 0).
 *  *samples (when non-null) receives the sample count. */
std::optional<double> measureExposureRatio(const Image<float>& merged, const uint16_t* longFrame, const AlignmentField& field,
                                           const FrameMetadata& longMeta, const FrameMetadata& refMeta, size_t* samples);

struct BracketInputs {
    Image<float>* merged = nullptr;                  // in-out, DN above the reference black, base units
    const uint16_t* longFrame = nullptr;
    const FrameMetadata* longMeta = nullptr;
    const FrameMetadata* refMeta = nullptr;
    int width = 0, height = 0;
    const Pyramid* refPyramid = nullptr;
    const PlaneNoise* baseNoise = nullptr;           // one base frame at the reference's ISO and exposure; also the
                                                     // noise alignFrame gets for l' (see bracketMerge)
    const PlaneNoise* longNoise = nullptr;           // the long frame at its ISO and exposure
    int baseFrames = 0;                              // frames merged into *merged
};

/** normalise (nominal ratio) -> buildPyramid + alignFrame against refPyramid -> measureExposureRatio -> hl_bracket_fuse.
 *  The nominal ratio is (t_l iso_l) / (t_ref iso_ref). A l' normalised with the wrong ratio is uniformly darker or
 *  brighter than the reference, which moves tiles along the local gradient and pulls the measured median towards the
 *  normalisation ratio. So while the measured ratio differs from the ratio l' was normalised with by more than 2%, the
 *  long frame is normalised again with the measured ratio, aligned again and the ratio measured again (at most 3 times;
 *  stats->realigned, stats->alignPasses), and the last measurement is used for fusion. The warning
 *  "exposure ratio measured <m>, nominal <n>" names that measurement when |m / n - 1| > params.ratioTolerance. alignFrame gets *baseNoise (one base frame) for l', whose noise
 *  (a s / r + b / r^2 in base units) is lower: the zero-bias threshold is then larger than l' needs, which is
 *  conservative (small shifts on weak texture stay at zero rather than follow noise). The normalised long frame and its pyramid are released right after
 *  alignment; the fused image (tracked) replaces *merged. Peak tracked memory beyond the inputs: the normalised long frame
 *  2P and its pyramid during alignment, then the fused image 4P, the alignment field and the per-row statistics (no
 *  weight plane: the weight statistics are reductions inside hl_bracket_fuse).
 *  kInvalidInput for missing inputs, odd or mismatched sizes, baseFrames < 1, a nominal ratio that is not finite and > 0,
 *  or a white level not above the black; kBudgetExceeded when a buffer does not fit (*merged unchanged); kInternal if a
 *  Halide stage fails. stats is filled on success. */
Status bracketMerge(const BracketInputs& in, const BracketParams& params, const AlignParams& align, MemoryBudget& budget,
                    BracketStats* stats);

}  // namespace edgecam
