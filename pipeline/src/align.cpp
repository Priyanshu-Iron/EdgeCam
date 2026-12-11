#include "align.h"

#include <HalideBuffer.h>

#include <algorithm>
#include <cmath>
#include <optional>
#include <string>
#include <utility>

#include "hl_align_l1.h"
#include "hl_align_l2.h"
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

// ---- Alignment ----

constexpr int kCoarseTile = 8, kStride = 8, kFineOrigin = -8;
constexpr double kZeroBias = 0.15;   // spec 6.4 zero-bias, in units of 256 x expected

// Spec 6.4's residual normaliser of L0 tile (i, j): expected = (2 / sqrt(pi)) sigma_g at the tile's mean signal, the
// mean of refGrey over the tile's clamped support minus blackMean (at least 0). 0 for an empty image.
double tileExpected(const Image<uint16_t>& refGrey, int i, int j, const PlaneNoise& noise, double blackMean) {
    const int w = refGrey.width(), h = refGrey.height();
    if (w <= 0 || h <= 0) return 0;
    const uint16_t* g = refGrey.data();
    double sum = 0;
    for (int y = kStride * j + kFineOrigin; y < kStride * j + kFineOrigin + 16; ++y) {
        const uint16_t* row = g + size_t(std::clamp(y, 0, h - 1)) * w;
        for (int x = kStride * i + kFineOrigin; x < kStride * i + kFineOrigin + 16; ++x) sum += row[std::clamp(x, 0, w - 1)];
    }
    const double signal = std::max(0.0, sum / 256.0 - blackMean);
    double var = 0;
    for (int p = 0; p < 4; ++p) var += pixelVariance(noise, p, signal);
    const double sigmaG = std::sqrt(std::max(0.0, noise.correlationFactor * var / 16.0));
    return 2.0 / std::sqrt(M_PI) * sigmaG;
}

// Spread of a tile distance relative to a whole tile: sqrt(256 / n_eff), n_eff = (sum m)^2 / sum m^2 over the sample
// multiplicities m of the tile's support after edge clamping (separable). 1 for a tile inside the image; larger at the
// border, where the clamped row or column is counted up to 9 times and the distance is correspondingly noisier.
double clampSpread(int i, int j, int w, int h) {
    auto neff1d = [](int start, int size) {
        double s = 0, s2 = 0;
        int run = 0, last = -1;
        for (int k = start; k < start + 16; ++k) {
            const int c = std::clamp(k, 0, size - 1);
            if (c == last) {
                ++run;
            } else {
                s2 += double(run) * run;
                run = 1;
                last = c;
            }
            s += 1;
        }
        s2 += double(run) * run;
        return s * s / s2;
    };
    if (w <= 0 || h <= 0) return 1;
    const double neff = neff1d(kStride * i + kFineOrigin, w) * neff1d(kStride * j + kFineOrigin, h);
    return std::sqrt(256.0 / neff);
}
constexpr int kFactor[4] = {2, 4, 4, 0};   // kFactor[l]: size ratio of level l + 1 to level l

int ceilDiv(int a, int b) { return (a + b - 1) / b; }

AlignmentField emptyField(int tilesX, int tilesY) {
    AlignmentField f;
    f.tilesX = tilesX;
    f.tilesY = tilesY;
    f.offsets.assign(size_t(tilesX) * tilesY * 2, 0);
    f.distance.assign(size_t(tilesX) * tilesY, 0.f);
    return f;
}

// One generator call on level images ref and alt with the start field init (same grid as out). sums, when not null,
// receives the exact integer distance D of each tile.
Status search(bool fine, const Image<uint16_t>& ref, const Image<uint16_t>& alt, const AlignmentField& init, int radius,
              AlignmentField* out, std::vector<uint64_t>* sums = nullptr) {
    *out = emptyField(init.tilesX, init.tilesY);
    std::vector<uint64_t> localSums;
    std::vector<uint64_t>& d = sums ? *sums : localSums;
    d.assign(size_t(init.tilesX) * init.tilesY, 0);
    // The generated functions only read ref, alt and init; the const_casts are confined to these views.
    Halide::Runtime::Buffer<uint16_t> r(const_cast<uint16_t*>(ref.data()), ref.width(), ref.height());
    Halide::Runtime::Buffer<uint16_t> a(const_cast<uint16_t*>(alt.data()), alt.width(), alt.height());
    Halide::Runtime::Buffer<int16_t> in(const_cast<int16_t*>(init.offsets.data()), init.tilesX, init.tilesY, 2);
    Halide::Runtime::Buffer<int16_t> offs(out->offsets.data(), out->tilesX, out->tilesY, 2);
    Halide::Runtime::Buffer<float> dist(out->distance.data(), out->tilesX, out->tilesY);
    Halide::Runtime::Buffer<uint64_t> sum(d.data(), out->tilesX, out->tilesY);
    const int err = fine ? hl_align_l1(r, a, in, radius, kStride, kFineOrigin, offs, dist, sum)
                         : hl_align_l2(r, a, in, radius, kStride, 0, offs, dist, sum);
    if (err != 0) return {StatusCode::kInternal, std::string(fine ? "hl_align_l1" : "hl_align_l2") + " failed (" + std::to_string(err) + ")"};
    return {};
}

}  // namespace

namespace detail {

void coarseTiles(int c, int factor, int n, int* holder, int* neighbour) {
    const int span = kCoarseTile * factor;           // one coarser tile in fine pixels
    const int k = c >= 0 ? c / span : -((-c + span - 1) / span);
    const int side = (c - k * span) < span / 2 ? -1 : 1;
    *holder = std::clamp(k, 0, n - 1);
    *neighbour = std::clamp(k + side, 0, n - 1);
}

}  // namespace detail

namespace {

using detail::coarseTiles;

// The start field of a finer level: for each tile, the best of the three candidates from the coarser field.
Status startField(bool fine, const Image<uint16_t>& ref, const Image<uint16_t>& alt, const AlignmentField& coarse,
                  int factor, int tilesX, int tilesY, AlignmentField* start) {
    const int tile = fine ? 16 : kCoarseTile, origin = fine ? kFineOrigin : 0;
    const size_t cPlane = size_t(coarse.tilesX) * coarse.tilesY, plane = size_t(tilesX) * tilesY;
    AlignmentField cand[3] = {emptyField(tilesX, tilesY), emptyField(tilesX, tilesY), emptyField(tilesX, tilesY)};
    for (int j = 0; j < tilesY; ++j) {
        int ky = 0, ny = 0;
        coarseTiles(kStride * j + origin + tile / 2, factor, coarse.tilesY, &ky, &ny);
        for (int i = 0; i < tilesX; ++i) {
            int kx = 0, nx = 0;
            coarseTiles(kStride * i + origin + tile / 2, factor, coarse.tilesX, &kx, &nx);
            const size_t src[3] = {size_t(ky) * coarse.tilesX + kx, size_t(ky) * coarse.tilesX + nx,
                                   size_t(ny) * coarse.tilesX + kx};
            const size_t t = size_t(j) * tilesX + i;
            for (int n = 0; n < 3; ++n) {
                cand[n].offsets[t] = int16_t(coarse.offsets[src[n]] * factor);
                cand[n].offsets[plane + t] = int16_t(coarse.offsets[cPlane + src[n]] * factor);
            }
        }
    }
    // Scored at radius 0, so each candidate's offsets are unchanged; only its exact distance is kept.
    std::vector<uint64_t> sums[3];
    AlignmentField scored;
    for (int n = 0; n < 3; ++n) {
        Status s = search(fine, ref, alt, cand[n], 0, &scored, &sums[n]);
        if (!s.ok()) return s;
    }
    *start = emptyField(tilesX, tilesY);
    for (size_t t = 0; t < plane; ++t) {
        int bestN = 0;
        for (int n = 1; n < 3; ++n)
            if (sums[n][t] < sums[bestN][t]) bestN = n;
        start->offsets[t] = cand[bestN].offsets[t];
        start->offsets[plane + t] = cand[bestN].offsets[plane + t];
    }
    return {};
}

// Spec 6.4 zero-bias: offset 0 is scored at L0 (radius 0 from a zero start); tile t keeps offset (0, 0) unless the
// search's best distance beats it by more than kZeroBias x 256 x expected_t (x clampSpread for border tiles, whose
// clamped support makes the distance noisier; 1 inside the image). Distances are exact integer sums.
Status zeroBias(const Image<uint16_t>& r0, const Image<uint16_t>& a0, const std::vector<uint64_t>& best, const PlaneNoise& noise,
                double blackMean, AlignmentField* field) {
    std::vector<uint64_t> d0;
    AlignmentField zero;
    Status s = search(true, r0, a0, emptyField(field->tilesX, field->tilesY), 0, &zero, &d0);
    if (!s.ok()) return s;
    const size_t plane = size_t(field->tilesX) * field->tilesY;
    for (int j = 0; j < field->tilesY; ++j) {
        for (int i = 0; i < field->tilesX; ++i) {
            const size_t t = size_t(j) * field->tilesX + i;
            if (field->offsets[t] == 0 && field->offsets[plane + t] == 0) continue;
            const double tau = kZeroBias * 256.0 * tileExpected(r0, i, j, noise, blackMean) * clampSpread(i, j, r0.width(), r0.height());
            if (double(d0[t]) - double(best[t]) > tau) continue;
            field->offsets[t] = 0;
            field->offsets[plane + t] = 0;
            field->distance[t] = zero.distance[t];
        }
    }
    return {};
}

Status align(const Pyramid& ref, const Pyramid& alt, const AlignParams& params, const PlaneNoise& noise, double blackMean,
             AlignmentField* out) {
    // L3: one search from offset 0.
    const Image<uint16_t>& r3 = ref.levels[3];
    AlignmentField field;
    Status s = search(false, r3, alt.levels[3], emptyField(ceilDiv(r3.width(), kCoarseTile), ceilDiv(r3.height(), kCoarseTile)),
                      params.searchRadiusCoarse, &field);
    if (!s.ok()) return s;
    for (int l = 2; l >= 0; --l) {
        const bool fine = l == 0;
        const Image<uint16_t>& r = ref.levels[l];
        const int tilesX = fine ? r.width() / kStride + 1 : ceilDiv(r.width(), kCoarseTile);
        const int tilesY = fine ? r.height() / kStride + 1 : ceilDiv(r.height(), kCoarseTile);
        AlignmentField start;
        s = startField(fine, r, alt.levels[l], field, kFactor[l], tilesX, tilesY, &start);
        if (!s.ok()) return s;
        std::vector<uint64_t> best;
        s = search(fine, r, alt.levels[l], start, fine ? params.searchRadiusFine : params.searchRadiusCoarse, &field, &best);
        if (!s.ok()) return s;
        if (fine) {
            s = zeroBias(r, alt.levels[0], best, noise, blackMean, &field);
            if (!s.ok()) return s;
        }
    }
    *out = std::move(field);
    return {};
}

}  // namespace

AlignmentField zeroField(int greyWidth, int greyHeight) {
    return emptyField(std::max(greyWidth, 0) / kStride + 1, std::max(greyHeight, 0) / kStride + 1);
}

Status alignFrame(const Pyramid& ref, const Pyramid& alt, const AlignParams& params, const PlaneNoise& noise, double blackMean,
                  AlignmentField* out) {
    if (out == nullptr) return {StatusCode::kInvalidInput, "alignFrame: no output field"};
    *out = AlignmentField{};
    const int radii[2] = {params.searchRadiusCoarse, params.searchRadiusFine};
    for (int r : radii)
        if (r < 0 || r > 4) return {StatusCode::kInvalidInput, "alignFrame: search radius " + std::to_string(r) + " is outside [0, 4]"};
    for (int l = 0; l < 4; ++l) {
        const Image<uint16_t>& a = ref.levels[l];
        const Image<uint16_t>& b = alt.levels[l];
        if (a.width() <= 0 || a.height() <= 0 || b.width() <= 0 || b.height() <= 0)
            return {StatusCode::kInvalidInput, "alignFrame: pyramid level " + std::to_string(l) + " is empty"};
        if (a.width() != b.width() || a.height() != b.height())
            return {StatusCode::kInvalidInput, "alignFrame: pyramid level " + std::to_string(l) + " sizes differ (" +
                                                   std::to_string(a.width()) + "x" + std::to_string(a.height()) + " and " +
                                                   std::to_string(b.width()) + "x" + std::to_string(b.height()) + ")"};
    }
    AlignmentField f;
    Status s = align(ref, alt, params, noise, blackMean, &f);
    if (!s.ok()) return s;
    *out = std::move(f);
    return {};
}

ResidualStats residualStats(const AlignmentField& f, const Image<uint16_t>& refGrey, const PlaneNoise& noise, double blackMean) {
    ResidualStats out;
    const size_t plane = size_t(f.tilesX) * f.tilesY;
    if (plane == 0 || f.offsets.size() != 2 * plane || f.distance.size() != plane) return out;
    std::vector<double> ratios;
    ratios.reserve(plane);
    double sumOffset = 0;
    for (int j = 0; j < f.tilesY; ++j) {
        for (int i = 0; i < f.tilesX; ++i) {
            const size_t t = size_t(j) * f.tilesX + i;
            const double ox = f.offsets[t], oy = f.offsets[plane + t];
            const double len = std::sqrt(ox * ox + oy * oy);
            sumOffset += len;
            out.maxOffsetPx = std::max(out.maxOffsetPx, len);
            const double expected = tileExpected(refGrey, i, j, noise, blackMean);
            if (expected > 0) ratios.push_back(double(f.distance[t]) / expected);
        }
    }
    out.meanOffsetPx = sumOffset / double(plane);
    if (!ratios.empty()) {
        std::sort(ratios.begin(), ratios.end());
        const size_t n = ratios.size();
        out.median = n % 2 ? ratios[n / 2] : 0.5 * (ratios[n / 2 - 1] + ratios[n / 2]);
        out.p90 = ratios[size_t(std::ceil(0.9 * double(n))) - 1];
    }
    return out;
}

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
