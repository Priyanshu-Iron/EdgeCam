#include "finish.h"

#include <HalideBuffer.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <string>
#include <utility>
#include <vector>

#include "gain_map.h"
#include "hl_collapse_level.h"
#include "hl_finish_linear.h"
#include "hl_finish_output.h"
#include "hl_fusion_inputs.h"
#include "hl_fusion_level.h"
#include "hl_pyr_down_f32.h"
#include "hl_pyr_up_f32.h"

namespace edgecam {

namespace {

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, "finishLinear: " + message}; }

std::string size3(int w, int h, int c) { return std::to_string(w) + "x" + std::to_string(h) + "x" + std::to_string(c); }

}  // namespace

ShadingDecision shadingFor(const Calibration* cal) {
    if (cal == nullptr) return {false, "no calibration"};
    const ShadingCalibration& s = cal->shading;
    if (s.status == "measured") {
        if (!s.rawShadingApplied.has_value()) return {false, "shading inconclusive"};   // the store cannot tell: never guess
        if (*s.rawShadingApplied) return {false, "raw already shaded"};
        return {true, "raw not shaded: gain map applied"};
    }
    if (s.status == "inconclusive") return {false, "shading inconclusive"};
    return {false, "shading skipped"};
}

Status finishLinear(const Image<float>& merged, const FrameMetadata& ref, Cfa cfa, const ColourSetup& colour,
                    const Calibration* cal, const ShadingDecision& shading, const FinishParams& params, Image<float>* rgb) {
    if (rgb == nullptr) return invalid("no output image");
    const int w = merged.width(), h = merged.height();
    if (merged.channels() != 1 || w < 4 || h < 4 || w % 2 != 0 || h % 2 != 0)
        return invalid("merged image is " + size3(w, h, merged.channels()) + ", expected even sizes of at least 4 and 1 channel");
    if (rgb->width() != w || rgb->height() != h || rgb->channels() != 3)
        return invalid("output image is " + size3(rgb->width(), rgb->height(), rgb->channels()) + ", expected " + size3(w, h, 3));

    // Step 1: the reference frame's white and the mean of its four black levels.
    double black = 0;
    for (float b : ref.blackLevel) black += double(b) / 4;
    const double span = double(ref.whiteLevel) - black;
    if (!std::isfinite(span) || !(span > 0))
        return invalid("white level " + std::to_string(ref.whiteLevel) + " is not above the black level " + std::to_string(black));

    const double strength = params.shadingStrength;
    if (!std::isfinite(strength) || strength < 0)
        return invalid("shadingStrength " + std::to_string(strength) + " must be finite and >= 0");
    for (float g : colour.wbPerPosition)
        if (!std::isfinite(g) || !(g > 0)) return invalid("white balance gains must be finite and positive");
    for (float v : colour.ccm)
        if (!std::isfinite(v)) return invalid("colour matrix must be finite");

    // Step 2's gain map: only on the decision to apply, and then it must be a measured map for this frame size.
    Halide::Runtime::Buffer<float> gains;
    if (shading.apply) {
        if (cal == nullptr) return invalid("shading decision says apply but there is no calibration");
        const ShadingCalibration& s = cal->shading;
        if (s.status != "measured" || s.gridWidth < 2 || s.gridHeight < 2 ||
            s.gains.size() != size_t(s.gridWidth) * size_t(s.gridHeight) * 4)
            return invalid("shading decision says apply but the calibration has no measured gain map");
        if (cal->sensor.width != w || cal->sensor.height != h)
            return invalid("gain map is for " + std::to_string(cal->sensor.width) + "x" + std::to_string(cal->sensor.height) +
                           " frames, the image is " + std::to_string(w) + "x" + std::to_string(h));
        for (float g : s.gains)
            if (!std::isfinite(g) || !(g > 0)) return invalid("gain map values must be finite and positive");
        // The generated function only reads the gains; the const_cast is confined to this view.
        gains = Halide::Runtime::Buffer<float>(const_cast<float*>(s.gains.data()), 4, s.gridWidth, s.gridHeight);
    } else {
        gains = Halide::Runtime::Buffer<float>(4, 2, 2);   // unused (applyShading 0)
        gains.fill(1.f);
    }

    Halide::Runtime::Buffer<float> wb(4), ccm(9);
    for (int p = 0; p < 4; ++p) wb(p) = colour.wbPerPosition[size_t(p)];
    for (int i = 0; i < 9; ++i) ccm(i) = colour.ccm[size_t(i)];

    Halide::Runtime::Buffer<float> in(const_cast<float*>(merged.data()), w, h);
    Halide::Runtime::Buffer<float> out = rgb->buffer();
    const int err = hl_finish_linear(in, gains, shading.apply ? 1 : 0, float(strength), wb, ccm, float(1.0 / span),
                                     static_cast<int>(cfa), out);
    if (err != 0) return {StatusCode::kInternal, "hl_finish_linear failed (" + std::to_string(err) + ")"};
    return {};
}

// ---------------------------------------------------------------------------------------------------------------------
// Tone part: spec 6.6 steps 6 to 10.
//
// Buffers (all through the budget), for P pixels: the caller's linear RGB 12P; Y 4P; the two encoded exposures and the
// short weight 12P with their Gaussian pyramids (at most 4/3 of that); the fused Laplacian level 0 (4P, allocated while
// the Gaussian pyramids are live: the peak, 20P plus two strip temporaries); the 8-bit output. The up-sampled coarse
// levels are never held at full size: each level is processed in strips of kStripRows rows, so up(G_{k+1}) and
// up(F_{k+1}) live only in two strip buffers. Spec section 8 counts 16P x 4/3 for this part.

namespace {

constexpr int kStripRows = 32;        // rows per strip of the up-sampled temporaries
constexpr int kMaxSmallestSide = 32;  // pyramids go down to a smallest side of at most 32 pixels
constexpr int kMaxKernelRadius = 4;   // at most 9 sharpening taps (hl_finish_output)

using HBuffer = Halide::Runtime::Buffer<float>;

Status toneInvalid(const std::string& message) { return {StatusCode::kInvalidInput, "toneAndOutput: " + message}; }

Status halideFailed(const char* name, int err) {
    return {StatusCode::kInternal, std::string(name) + " failed (" + std::to_string(err) + ")"};
}

// The generated functions only read their inputs; the const_cast is confined to these views.
HBuffer view(const Image<float>& img) { return const_cast<Image<float>&>(img).buffer(); }

Status allocate(MemoryBudget& budget, int w, int h, int c, const char* what, Image<float>* img) {
    std::optional<Image<float>> a = Image<float>::allocate(budget, w, h, c);
    if (!a)
        return {StatusCode::kBudgetExceeded,
                std::string("toneAndOutput: ") + what + " (" + std::to_string(size_t(w) * size_t(h) * size_t(c) * sizeof(float)) +
                    " bytes) does not fit the memory budget (" + std::to_string(budget.current()) + " of " +
                    std::to_string(budget.limit()) + " bytes in use)"};
    *img = std::move(*a);
    return {};
}

// Bytes counted in the budget for an untracked container (the 8-bit output handed to the caller).
class Reservation {
public:
    Reservation(MemoryBudget& budget, size_t bytes) : budget_(budget), bytes_(budget.reserve(bytes) ? bytes : 0), ok_(bytes_ == bytes) {}
    Reservation(const Reservation&) = delete;
    Reservation& operator=(const Reservation&) = delete;
    ~Reservation() { budget_.release(bytes_); }
    bool ok() const { return ok_; }

private:
    MemoryBudget& budget_;
    size_t bytes_;
    bool ok_;
};

// Level sizes: level 0 is w x h; each next level is ceil(w / 2) x ceil(h / 2) until the smallest side is at most 32.
std::vector<std::array<int, 2>> pyramidSizes(int w, int h) {
    std::vector<std::array<int, 2>> sizes{{w, h}};
    while (std::min(sizes.back()[0], sizes.back()[1]) > kMaxSmallestSide)
        sizes.push_back({(sizes.back()[0] + 1) / 2, (sizes.back()[1] + 1) / 2});
    return sizes;
}

// Rows [y0, y0 + n) of a strip buffer sized for level 0's width, viewed as a w x n region of a level.
HBuffer stripView(Image<float>& temp, int w, int y0, int n) {
    HBuffer b(temp.data(), w, n);
    b.translate(1, y0);
    return b;
}

// Spec 6.6 step 7, fusion only: Laplacian pyramids of the two encoded exposures blended with the Gaussian pyramid of the
// short weight (the long weight is 1 - W), then collapsed. Independent of Y and of how the inputs were made.
Status fusePyramids(Image<float>&& shortEnc, Image<float>&& longEnc, Image<float>&& weightShort, MemoryBudget& budget,
                    Image<float>* fused) {
    const int w0 = shortEnc.width(), h0 = shortEnc.height();
    const std::vector<std::array<int, 2>> sizes = pyramidSizes(w0, h0);
    const size_t top = sizes.size() - 1;

    std::vector<Image<float>> gs(sizes.size()), gl(sizes.size()), gw(sizes.size());
    gs[0] = std::move(shortEnc);
    gl[0] = std::move(longEnc);
    gw[0] = std::move(weightShort);
    for (size_t k = 1; k <= top; ++k) {
        const int w = sizes[k][0], h = sizes[k][1];
        for (auto* level : {&gs, &gl, &gw}) {
            if (Status s = allocate(budget, w, h, 1, "Gaussian pyramid level", &(*level)[k]); !s.ok()) return s;
            if (int err = hl_pyr_down_f32(view((*level)[k - 1]), (*level)[k].buffer()); err != 0) return halideFailed("hl_pyr_down_f32", err);
        }
    }

    const int stripRows = std::min(kStripRows, h0);
    Image<float> tempA, tempB;
    if (Status s = allocate(budget, w0, stripRows, 1, "up-sampling strip", &tempA); !s.ok()) return s;
    if (Status s = allocate(budget, w0, stripRows, 1, "up-sampling strip", &tempB); !s.ok()) return s;

    // Fused Laplacian, finest level first; each level's Gaussians are released once their level is done (the coarser
    // ones are still needed for up-sampling into the next level).
    std::vector<Image<float>> lap(sizes.size());
    for (size_t k = 0; k <= top; ++k) {
        const int w = sizes[k][0], h = sizes[k][1];
        if (Status s = allocate(budget, w, h, 1, "fused Laplacian level", &lap[k]); !s.ok()) return s;
        for (int y0 = 0; y0 < h; y0 += stripRows) {
            const int n = std::min(stripRows, h - y0);
            HBuffer upS = stripView(tempA, w, y0, n), upL = stripView(tempB, w, y0, n);
            if (k < top) {
                if (int err = hl_pyr_up_f32(view(gs[k + 1]), upS); err != 0) return halideFailed("hl_pyr_up_f32", err);
                if (int err = hl_pyr_up_f32(view(gl[k + 1]), upL); err != 0) return halideFailed("hl_pyr_up_f32", err);
            } else {   // the coarsest level keeps the Gaussians themselves
                upS.fill(0.f);
                upL.fill(0.f);
            }
            if (int err = hl_fusion_level(view(gs[k]), upS, view(gl[k]), upL, view(gw[k]), lap[k].buffer().cropped(1, y0, n)); err != 0)
                return halideFailed("hl_fusion_level", err);
        }
        gs[k].reset();
        gl[k].reset();
        gw[k].reset();
    }
    tempB.reset();

    // Collapse, coarsest level first: F_k = L_k + up(F_{k+1}).
    Image<float> f = std::move(lap[top]);
    for (size_t k = top; k-- > 0;) {
        const int w = sizes[k][0], h = sizes[k][1];
        Image<float> next;
        if (Status s = allocate(budget, w, h, 1, "collapsed level", &next); !s.ok()) return s;
        for (int y0 = 0; y0 < h; y0 += stripRows) {
            const int n = std::min(stripRows, h - y0);
            HBuffer up = stripView(tempA, w, y0, n);
            if (int err = hl_pyr_up_f32(view(f), up); err != 0) return halideFailed("hl_pyr_up_f32", err);
            if (int err = hl_collapse_level(view(lap[k]), up, next.buffer().cropped(1, y0, n)); err != 0)
                return halideFailed("hl_collapse_level", err);
        }
        lap[k].reset();
        f = std::move(next);
    }
    *fused = std::move(f);
    return {};
}

bool finite(double v) { return std::isfinite(v); }

}  // namespace

// Normalised Gaussian taps of radius ceil(3 sigma).
std::vector<float> gaussianKernel(double sigma) {
    if (sigma * sigma == 0) return {1.f};
    const int radius = int(std::ceil(3 * sigma));
    std::vector<double> taps(size_t(2 * radius + 1));
    double sum = 0;
    for (int i = -radius; i <= radius; ++i) sum += taps[size_t(i + radius)] = std::exp(-double(i) * i / (2 * sigma * sigma));
    std::vector<float> out(taps.size());
    for (size_t i = 0; i < taps.size(); ++i) out[i] = float(taps[i] / sum);
    return out;
}

float linearLuma(float r, float g, float b) {
    // No multiply-add contraction (explicitly off, and separate statements besides): the same rounding as the
    // generator's strict_float (a r + b g) + c b.
#if defined(__clang__)
#pragma clang fp contract(off)
#endif
    const float pr = 0.2126f * r;
    const float pg = 0.7152f * g;
    const float pb = 0.0722f * b;
    const float sum = pr + pg;
    return sum + pb;
}

double autoGain(const Image<float>& rgb, double maxAutoGain) {
    const int w = rgb.width(), h = rgb.height();
    const size_t plane = size_t(w) * size_t(h);
    const float* r = rgb.data();
    const float* g = r + plane;
    const float* b = g + plane;
    auto lumaAt = [&](int x, int y) {
        const size_t i = size_t(y) * size_t(w) + size_t(x);
        return double(linearLuma(r[i], g[i], b[i]));
    };
    // Whole 8x8 blocks; an image smaller than one block is one block.
    const int bw = w >= 8 ? 8 : w, bh = h >= 8 ? 8 : h;
    const int nx = w / bw, ny = h / bh;
    std::vector<double> means;
    means.reserve(size_t(nx) * size_t(ny));
    for (int by = 0; by < ny; ++by)
        for (int bx = 0; bx < nx; ++bx) {
            double sum = 0;
            for (int y = by * bh; y < (by + 1) * bh; ++y)
                for (int x = bx * bw; x < (bx + 1) * bw; ++x) sum += lumaAt(x, y);
            means.push_back(sum / (double(bw) * bh));
        }
    if (means.empty()) return std::max(1.0, std::min(1.0, maxAutoGain));
    std::sort(means.begin(), means.end());
    const size_t n = means.size();
    const double median = n % 2 == 1 ? means[n / 2] : 0.5 * (means[n / 2 - 1] + means[n / 2]);
    const double gain = median > 0 ? 0.18 / median : maxAutoGain;
    return std::min(std::max(gain, 1.0), maxAutoGain);
}

Status toneAndOutput(Image<float>&& rgbIn, const DngColorInfo& dng, const FinishParams& params, MemoryBudget& budget,
                     FinishedOutput* out, double* gainUsed) {
    Image<float> rgb = std::move(rgbIn);   // owned here: released on every return
    if (out == nullptr || gainUsed == nullptr) return toneInvalid("no output");
    GainMapParams none;
    none.enabled = false;
    ToneOutput o;
    if (Status s = toneAndOutput(std::move(rgb), dng, params, none, budget, &o); !s.ok()) return s;
    *out = std::move(o.finished);
    *gainUsed = o.gainUsed;
    return {};
}

Status toneAndOutput(Image<float>&& rgbIn, const DngColorInfo& dng, const FinishParams& params, const GainMapParams& gainMap,
                     MemoryBudget& budget, ToneOutput* result, const FrameMetadata& ref) {
    Image<float> rgb = std::move(rgbIn);   // owned here: released on every return
    if (result == nullptr) return toneInvalid("no output");
    const int w = rgb.width(), h = rgb.height();
    if (rgb.channels() != 3 || w < 1 || h < 1)
        return toneInvalid("linear RGB is " + std::to_string(w) + "x" + std::to_string(h) + "x" + std::to_string(rgb.channels()) +
                           ", expected 3 channels");

    // Parameters.
    if (!finite(params.compression) || params.compression < 1) return toneInvalid("compression must be finite and >= 1");
    // x + c (3x^2 - 2x^3 - x) has slope 1 + c (6x - 6x^2 - 1) in [1 - c, 1 + c / 2] on [0, 1]: monotone exactly for c in
    // [-2, 1]. Outside that the global tone curve folds over (tones invert), so it is refused.
    if (!finite(params.contrast) || params.contrast < -2 || params.contrast > 1)
        return toneInvalid("contrast " + std::to_string(params.contrast) + " must be in [-2, 1] (a monotone tone curve)");
    if (!finite(params.sharpenAmount) || params.sharpenAmount < 0) return toneInvalid("sharpenAmount must be finite and >= 0");
    if (!finite(params.sharpenSigma) || !(params.sharpenSigma > 0) || std::ceil(3 * params.sharpenSigma) > kMaxKernelRadius)
        return toneInvalid("sharpenSigma " + std::to_string(params.sharpenSigma) + " must be in (0, " +
                           std::to_string(kMaxKernelRadius / 3.0) + "] (at most 9 taps)");
    if (params.brightness.has_value() && (!finite(*params.brightness) || !(*params.brightness > 0)))
        return toneInvalid("brightness must be finite and positive");
    if (!params.brightness.has_value() && (!finite(params.maxAutoGain) || params.maxAutoGain < 1))
        return toneInvalid("maxAutoGain must be finite and >= 1");

    // Crop (spec 6.6 step 10): DefaultCropOrigin/Size; a DNG without the tags means the whole image.
    int cx = dng.defaultCropOrigin[0], cy = dng.defaultCropOrigin[1], cw = dng.defaultCropSize[0], ch = dng.defaultCropSize[1];
    if (cw == 0 && ch == 0 && cx == 0 && cy == 0) {
        cw = w;
        ch = h;
    }
    if (cx < 0 || cy < 0 || cw < 1 || ch < 1 || cx > w - cw || cy > h - ch)
        return toneInvalid("crop (" + std::to_string(cx) + ", " + std::to_string(cy) + ", " + std::to_string(cw) + "x" +
                           std::to_string(ch) + ") is not inside the " + std::to_string(w) + "x" + std::to_string(h) + " image");

    // Step 6: brightness.
    double gain = 1;
    std::optional<NightStats> night;
    double nightMs = 0;
    if (params.night.enabled) {
        night.emplace();
        if (Status s = nightGain(rgb, ref, params, budget, &*night); !s.ok()) return s;
        const auto start = std::chrono::steady_clock::now();
        Image<float> adjusted;
        if (Status s = nightAdjust(rgb, night->brightnessGain, night->blackFloor, params.night, budget, &adjusted);
            !s.ok()) return s;
        rgb = std::move(adjusted);
        nightMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
        // Gain is baked into adjusted RGB. Both fusion and the gain map must use unity here.
    } else {
        gain = params.brightness.has_value() ? *params.brightness : autoGain(rgb, params.maxAutoGain);
    }

    // Step 7, inputs: Y, the two encoded exposures and the short weight.
    Image<float> y, shortEnc, longEnc, weightShort;
    if (Status s = allocate(budget, w, h, 1, "Y", &y); !s.ok()) return s;
    if (Status s = allocate(budget, w, h, 1, "short exposure", &shortEnc); !s.ok()) return s;
    if (Status s = allocate(budget, w, h, 1, "long exposure", &longEnc); !s.ok()) return s;
    if (Status s = allocate(budget, w, h, 1, "short weight", &weightShort); !s.ok()) return s;
    if (int err = hl_fusion_inputs(rgb.buffer(), float(gain), float(params.compression), y.buffer(), shortEnc.buffer(),
                                   longEnc.buffer(), weightShort.buffer());
        err != 0)
        return halideFailed("hl_fusion_inputs", err);

    // Step 7, fusion.
    Image<float> fused;
    if (Status s = fusePyramids(std::move(shortEnc), std::move(longEnc), std::move(weightShort), budget, &fused); !s.ok()) return s;

    // Steps 7 (ratio) to 10.
    const size_t outBytes = size_t(cw) * size_t(ch) * 3;
    Reservation reservation(budget, outBytes);
    if (!reservation.ok())
        return {StatusCode::kBudgetExceeded, "toneAndOutput: 8-bit output (" + std::to_string(outBytes) +
                                                 " bytes) does not fit the memory budget (" + std::to_string(budget.current()) +
                                                 " of " + std::to_string(budget.limit()) + " bytes in use)"};
    std::vector<uint8_t> pixels(outBytes);
    const std::vector<float> taps = gaussianKernel(params.sharpenSigma);
    HBuffer kernel(const_cast<float*>(taps.data()), int(taps.size()));
    Halide::Runtime::Buffer<uint8_t> outBuf = Halide::Runtime::Buffer<uint8_t>::make_interleaved(pixels.data(), cw, ch, 3);
    if (int err = hl_finish_output(rgb.buffer(), y.buffer(), fused.buffer(), float(gain), float(params.contrast),
                                   float(params.sharpenAmount), kernel, cx, cy, cw, ch, outBuf);
        err != 0)
        return halideFailed("hl_finish_output", err);
    rgb.reset();
    fused.reset();

    FinishedOutput finished;
    finished.width = cw;
    finished.height = ch;
    finished.rgb = std::move(pixels);

    // M3 spec 6.5: the gain map, while Y and the 8-bit output are alive.
    std::optional<GainMapOutput> map;
    double gainMapMs = 0;
    if (gainMap.enabled) {
        const auto t = std::chrono::steady_clock::now();
        GainMapOutput m;
        if (Status s = computeGainMap(y, gain, cx, cy, finished, gainMap, budget, &m); !s.ok()) return s;
        map = std::move(m);
        gainMapMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count();
    }
    y.reset();

    result->finished = std::move(finished);
    result->gainUsed = night ? night->brightnessGain : gain;
    result->night = std::move(night);
    result->nightAdjustMs = nightMs;
    result->gainMap = std::move(map);
    result->gainMapMs = gainMapMs;
    return {};
}

}  // namespace edgecam
