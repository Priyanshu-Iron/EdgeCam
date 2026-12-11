// Alignment (spec section 6.4): the grey image, the Gaussian pyramid it runs on, and the hierarchical tile search.
#pragma once

#include <array>
#include <cstdint>
#include <vector>

#include "edgecam/pipeline.h"
#include "memory.h"
#include "noise_model.h"

namespace edgecam {

/** Grey pyramid of one frame (spec 6.4): L0 grey (W/2 x H/2), L1 = L0 / 2, L2 = L1 / 4, L3 = L2 / 4.
 *  Each step of 2 is a [1 4 6 4 1] / 16 blur with clamped edges and a decimation, sizes rounded up. */
struct Pyramid {
    std::array<Image<uint16_t>, 4> levels;
};

/** Builds the pyramid of a width x height Bayer frame (row-major). Every level, and the two transient
 *  intermediate images (/2 steps inside L2 and L3), are allocated through budget; only the four levels stay
 *  tracked afterwards. kInvalidInput for a null frame or a size below 2x2, kBudgetExceeded when a level does
 *  not fit (out is left empty, nothing stays reserved), kInternal if a Halide stage fails. */
Status buildPyramid(const uint16_t* bayer, int width, int height, MemoryBudget& budget, Pyramid* out);

/** Alignment of one alternate frame on the L0 grid, which is the merge grid: tile (i, j) covers
 *  [8i - 8, 8i + 8) x [8j - 8, 8j + 8) of the grey image, i = 0 .. greyWidth / 8, j = 0 .. greyHeight / 8
 *  (257 x 193 on the main camera). Planar, as a (tilesX, tilesY, 2) buffer with x fastest:
 *  offsets[c * tilesX * tilesY + j * tilesX + i], c = 0 for x and 1 for y, in grey pixels (raw = 2x), meaning
 *  alt(u + o) ~ ref(u). distance[j * tilesX + i] is the L0 mean absolute difference per pixel at that offset.
 *  Per tile 2 int16 + 1 float = 8 bytes, the record that the stage A estimate counts (memory.h). */
struct AlignmentField {
    int tilesX = 0, tilesY = 0;
    std::vector<int16_t> offsets;
    std::vector<float> distance;
};

/** Coarse to fine search of alt against ref (spec 6.4). L3 starts from 0 with L2 distance and radius
 *  params.searchRadiusCoarse on 8x8 tiles at stride 8; L2 and L1 likewise; L0 uses 16x16 tiles at stride 8 from -8,
 *  L1 distance and params.searchRadiusFine. At each finer level three candidate starts come from the coarser field
 *  (the coarser tile holding the tile's centre, and its horizontal and vertical neighbours on the centre's side,
 *  clamped to the grid), scaled by 4, 4, 2; each is scored with radius 0, the lowest exact integer distance wins per tile
 *  (ties: that candidate order), and one search of the level's radius runs around it. Both pyramids must come from
 *  frames of the same size.
 *  Zero-bias (spec 6.4): after the L0 search, offset 0 is also scored (one radius-0 L1 call from a zero start), and a
 *  tile keeps offset (0, 0), with its zero distance, unless the best distance is lower than the zero distance by more
 *  than 0.15 x 256 x expected (exact integer sums), expected being the residual normaliser of residualStats below at the
 *  tile's mean signal (noise, blackMean). This is what makes spec 11's "nothing better than zero -> zero offsets" hold.
 *  kInvalidInput for a radius outside [0, 4], a null out, or empty or mismatched pyramids; kInternal if a Halide stage
 *  fails. On error out is left empty. */
Status alignFrame(const Pyramid& ref, const Pyramid& alt, const AlignParams& params, const PlaneNoise& noise, double blackMean,
                  AlignmentField* out);

namespace detail {
/** Candidate tiles of spec 6.4, exposed for tests. For fine coordinate c (fine pixels; a tile's centre) and a coarser
 *  grid of n tiles of 8 coarse pixels from 0 (factor = fine pixels per coarse pixel): holder = the coarser tile holding
 *  c, neighbour = the adjacent coarser tile on c's side of the holder's middle (the + side at exactly the middle),
 *  both clamped to [0, n). */
void coarseTiles(int c, int factor, int n, int* holder, int* neighbour);
}  // namespace detail

/** The reference frame's field: the L0 grid of a greyWidth x greyHeight grey image, all offsets and distances 0. */
AlignmentField zeroField(int greyWidth, int greyHeight);

/** Alignment residual summary for the report (spec 6.4, 6.8). Per tile, ratio = distance / expected with
 *  expected = (2 / sqrt(pi)) sigma_g, sigma_g^2 = F * sum_p pixelVariance(noise, p, s) / 16, F the noise's
 *  correlationFactor and s the mean of refGrey over the tile's clamped support minus blackMean (at least 0).
 *  median (mean of the middle two for an even count) and p90 (nearest rank) of the ratios; meanOffsetPx and
 *  maxOffsetPx of |offset| in grey pixels. refGrey is the reference's L0 grey image whose grid f is on. */
struct ResidualStats {
    double median = 0, p90 = 0, meanOffsetPx = 0, maxOffsetPx = 0;
};
ResidualStats residualStats(const AlignmentField& f, const Image<uint16_t>& refGrey, const PlaneNoise& noise, double blackMean);

}  // namespace edgecam
