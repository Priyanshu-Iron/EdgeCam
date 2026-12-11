#include "sharpness.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <numeric>
#include <optional>

#include "hl_band_energy.h"
#include "hl_quad_grey_f32.h"

namespace edgecam {
namespace {

// 1 - 2 K(0, 0) + sum K^2 for the separable [1 4 6 4 1] / 16 kernel: the band's share of white-noise variance.
constexpr double kWhiteNoiseFactor = 0.79351806640625;

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, "measureSharpness: " + message}; }

}  // namespace

Status measureSharpness(const BurstInput& burst, int frame, const PlaneNoise& noise, double correlationFactor,
                        MemoryBudget& budget, FrameSharpness* out) {
    if (out == nullptr) return invalid("no output");
    const int frames = int(burst.frames.size());
    if (frame < 0 || frame >= frames)
        return invalid("frame " + std::to_string(frame) + " is outside the " + std::to_string(frames) + " frames");
    const int w = burst.width, h = burst.height;
    if (w < 16 || h < 16 || w % 2 != 0 || h % 2 != 0)
        return invalid("frame size " + std::to_string(w) + "x" + std::to_string(h) + " must be even and at least 16x16");
    const size_t frameSize = size_t(w) * size_t(h);
    if (burst.pixels.size() != frameSize * size_t(frames))
        return invalid("pixel count " + std::to_string(burst.pixels.size()) + " is not " + std::to_string(frames) +
                       " frames of " + std::to_string(w) + "x" + std::to_string(h));
    if (!std::isfinite(correlationFactor) || !(correlationFactor > 0))
        return invalid("correlationFactor " + std::to_string(correlationFactor) + " must be finite and > 0");

    const int gw = w / 2, gh = h / 2;
    std::optional<Image<float>> grey = Image<float>::allocate(budget, gw, gh);
    std::optional<Image<float>> band = grey ? Image<float>::allocate(budget, gw, gh) : std::nullopt;
    if (!grey || !band) {
        const size_t bytes = size_t(2) * size_t(gw) * size_t(gh) * sizeof(float);
        return {StatusCode::kBudgetExceeded, "measureSharpness: grey and band images (" + std::to_string(bytes) +
                                                 " bytes) do not fit the memory budget (" + std::to_string(budget.current()) +
                                                 " of " + std::to_string(budget.limit()) + " bytes in use)"};
    }

    const FrameMetadata& meta = burst.frames[size_t(frame)];
    const uint16_t* px = burst.pixels.data() + frameSize * size_t(frame);
    Halide::Runtime::Buffer<float> black(4);
    for (int p = 0; p < 4; ++p) black(p) = meta.blackLevel[size_t(p)];
    // The generated functions only read the frame; the const_cast is confined to this view.
    Halide::Runtime::Buffer<uint16_t> bayer(const_cast<uint16_t*>(px), w, h);
    Halide::Runtime::Buffer<float> greyBuf = grey->buffer(), bandBuf = band->buffer();
    if (int err = hl_quad_grey_f32(bayer, black, greyBuf); err != 0)
        return {StatusCode::kInternal, "hl_quad_grey_f32 failed (" + std::to_string(err) + ")"};
    if (int err = hl_band_energy(greyBuf, bandBuf); err != 0)
        return {StatusCode::kInternal, "hl_band_energy failed (" + std::to_string(err) + ")"};

    // The central half of the grey image (as M2 6.3).
    const int u0 = gw / 4, u1 = u0 + std::max(gw / 2, 1);
    const int v0 = gh / 4, v1 = v0 + std::max(gh / 2, 1);
    const double count = double(u1 - u0) * double(v1 - v0);
    double energy = 0;
    std::array<double, 4> planeSum{};
    for (int v = v0; v < v1; ++v) {
        const float* b = band->data() + size_t(v) * size_t(gw);
        double rowSum = 0;
        for (int u = u0; u < u1; ++u) rowSum += double(b[u]) * double(b[u]);
        energy += rowSum;
        for (int p = 0; p < 4; ++p) {
            const uint16_t* r = px + size_t(2 * v + p / 2) * size_t(w) + size_t(p % 2);
            int64_t s = 0;
            for (int u = u0; u < u1; ++u) s += r[size_t(2 * u)];
            planeSum[size_t(p)] += double(s);
        }
    }
    grey->reset();
    band->reset();

    double variance = 0;
    for (int p = 0; p < 4; ++p) {
        const double sp = planeSum[size_t(p)] / count - double(meta.blackLevel[size_t(p)]);
        variance += pixelVariance(noise, p, sp);
    }
    FrameSharpness r;
    r.index = meta.manifestIndex >= 0 ? meta.manifestIndex : frame;
    r.energy = energy / count;
    r.noise = kWhiteNoiseFactor * correlationFactor * variance / 16.0;
    r.corrected = std::max(r.energy - r.noise, 0.0);
    *out = r;
    return {};
}

BlurDecision decideBlurRescue(std::vector<FrameSharpness> frames, const BlurRescueParams& params) {
    BlurDecision d;
    d.frames = std::move(frames);
    const size_t n = d.frames.size();
    for (FrameSharpness& f : d.frames) {
        f.relative = 0;
        f.weight = 1;
        f.rejected = false;
    }
    if (n == 0) {
        d.skippedReason = "no frames";
        return d;
    }
    size_t best = 0;
    for (size_t i = 1; i < n; ++i)
        if (d.frames[i].corrected > d.frames[best].corrected) best = i;
    const double maxCorrected = d.frames[best].corrected;
    if (maxCorrected > 0)
        for (FrameSharpness& f : d.frames) f.relative = f.corrected / maxCorrected;
    if (!(maxCorrected > 0) || maxCorrected < params.minDetailRatio * d.frames[best].noise) {
        d.skippedReason = "scene detail below noise";
        return d;
    }

    d.applied = true;
    const double span = params.fullAbove - params.rejectBelow;
    size_t positive = 0;
    for (FrameSharpness& f : d.frames) {
        f.weight = std::clamp((f.relative - params.rejectBelow) / span, 0.0, 1.0);
        f.rejected = f.weight == 0;
        positive += f.weight > 0 ? 1 : 0;
    }
    const size_t keep = std::min(size_t(std::max(params.minFrames, 1)), n);
    if (positive < keep) {
        std::vector<size_t> order(n);
        std::iota(order.begin(), order.end(), size_t(0));
        std::stable_sort(order.begin(), order.end(),
                         [&](size_t a, size_t b) { return d.frames[a].corrected > d.frames[b].corrected; });
        for (size_t k = 0; k < keep; ++k) {
            FrameSharpness& f = d.frames[order[k]];
            if (f.weight == 0) {
                f.weight = params.floorWeight;
                f.rejected = false;
            }
        }
    }
    return d;
}

int sharpestReference(const BlurDecision& decision) {
    int best = -1;
    for (size_t i = 0; i < decision.frames.size(); ++i) {
        const FrameSharpness& f = decision.frames[i];
        if (f.rejected) continue;
        const double key = decision.applied ? f.corrected : f.energy;
        if (best < 0) {
            best = int(i);
            continue;
        }
        const FrameSharpness& b = decision.frames[size_t(best)];
        if (key > (decision.applied ? b.corrected : b.energy)) best = int(i);
    }
    return best;
}

}  // namespace edgecam
