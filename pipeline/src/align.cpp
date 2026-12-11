#include "align.h"

#include <HalideBuffer.h>

#include <optional>
#include <string>
#include <utility>

#include "hl_bayer_to_grey.h"
#include "hl_downsample2.h"

namespace edgecam {

namespace {

Status overBudget(int width, int height, const MemoryBudget& budget) {
    return {StatusCode::kBudgetExceeded,
            "pyramid level " + std::to_string(width) + "x" + std::to_string(height) + " does not fit the memory budget (" +
                std::to_string(budget.current()) + " of " + std::to_string(budget.limit()) + " bytes in use)"};
}

// Blur and decimate by 2 into a new budget-tracked image of ceil(w / 2) x ceil(h / 2).
Status downsample(Image<uint16_t>& in, MemoryBudget& budget, Image<uint16_t>* out) {
    const int w = (in.width() + 1) / 2, h = (in.height() + 1) / 2;
    std::optional<Image<uint16_t>> img = Image<uint16_t>::allocate(budget, w, h);
    if (!img) return overBudget(w, h, budget);
    Halide::Runtime::Buffer<uint16_t> src = in.buffer();
    Halide::Runtime::Buffer<uint16_t> dst = img->buffer();
    if (hl_downsample2(src, dst) != 0) return {StatusCode::kInternal, "hl_downsample2 failed"};
    *out = std::move(*img);
    return {};
}

Status build(const uint16_t* bayer, int width, int height, MemoryBudget& budget, Pyramid* p) {
    const int gw = width / 2, gh = height / 2;
    std::optional<Image<uint16_t>> grey = Image<uint16_t>::allocate(budget, gw, gh);
    if (!grey) return overBudget(gw, gh, budget);
    // The generated function only reads its input; the const_cast is confined to the buffer view.
    Halide::Runtime::Buffer<uint16_t> src(const_cast<uint16_t*>(bayer), width, height);
    Halide::Runtime::Buffer<uint16_t> dst = grey->buffer();
    if (hl_bayer_to_grey(src, dst) != 0) return {StatusCode::kInternal, "hl_bayer_to_grey failed"};
    p->levels[0] = std::move(*grey);

    Status s = downsample(p->levels[0], budget, &p->levels[1]);
    if (!s.ok()) return s;
    // L2 and L3 are each two steps of 2 below the previous level; the intermediate is released at once.
    for (int l = 2; l < 4; ++l) {
        Image<uint16_t> half;
        s = downsample(p->levels[l - 1], budget, &half);
        if (!s.ok()) return s;
        s = downsample(half, budget, &p->levels[l]);
        if (!s.ok()) return s;
    }
    return {};
}

}  // namespace

Status buildPyramid(const uint16_t* bayer, int width, int height, MemoryBudget& budget, Pyramid* out) {
    if (out == nullptr) return {StatusCode::kInvalidInput, "buildPyramid: no output pyramid"};
    for (auto& level : out->levels) level.reset();
    if (bayer == nullptr) return {StatusCode::kInvalidInput, "buildPyramid: no frame"};
    if (width < 2 || height < 2) {
        return {StatusCode::kInvalidInput,
                "buildPyramid: frame " + std::to_string(width) + "x" + std::to_string(height) + " is smaller than 2x2"};
    }
    Pyramid p;
    Status s = build(bayer, width, height, budget, &p);
    if (!s.ok()) return s;   // p releases every level it holds
    *out = std::move(p);
    return {};
}

}  // namespace edgecam
