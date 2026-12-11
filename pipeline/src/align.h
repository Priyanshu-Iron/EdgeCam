// Alignment (spec section 6.4). This part: the grey image and the Gaussian pyramid it runs on.
#pragma once

#include <array>
#include <cstdint>

#include "edgecam/pipeline.h"
#include "memory.h"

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

}  // namespace edgecam
