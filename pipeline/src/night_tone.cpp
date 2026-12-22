#include "night_tone.h"

#include <algorithm>
#include <cmath>
#include <cstdio>

#include "finish.h"
#include "hl_night_adjust.h"

namespace edgecam {
namespace {

std::string format(double v) {
    char buf[32];
    std::snprintf(buf, sizeof buf, "%g", v);
    return buf;
}

size_t count(const Image<float>& im) { return size_t(im.width()) * size_t(im.height()); }

// Include partial right and bottom blocks, each with the same weight as a full block.
void blockMeans(const Image<float>& rgb, Image<float>& blocks) {
    const size_t plane = count(rgb);
    const auto* r = rgb.data();
    const auto* g = r + plane;
    const auto* b = g + plane;
    auto* dst = blocks.data();
    for (int top = 0; top < rgb.height(); top += 8) {
        const int bottom = std::min(top + 8, rgb.height());
        for (int left = 0; left < rgb.width(); left += 8) {
            const int right = std::min(left + 8, rgb.width());
            double sum = 0;
            for (int y = top; y < bottom; ++y)
                for (int x = left; x < right; ++x) {
                    const size_t i = size_t(y) * size_t(rgb.width()) + size_t(x);
                    sum += linearLuma(r[i], g[i], b[i]);
                }
            *dst++ = float(std::max(0.0, sum / ((bottom - top) * (right - left))));
        }
    }
}

double floorFromSorted(const float* data, size_t n, double gain, const NightToneParams& p) {
    const size_t rank = std::max(size_t(1), size_t(std::ceil(p.blackPercentile * double(n))));
    return std::clamp(gain * data[rank - 1], 0.0, p.blackMax);
}

}  // namespace

std::optional<double> sceneEv(const FrameMetadata& ref, double medianY) {
    if (!ref.fNumber || !std::isfinite(*ref.fNumber) || *ref.fNumber <= 0 || ref.iso <= 0 || ref.exposureNs <= 0)
        return std::nullopt;
    return 2 * std::log2(*ref.fNumber) - std::log2(double(ref.exposureNs) * 1e-9) +
           std::log2(100.0 / ref.iso) + std::log2(std::max(medianY, 1e-6) / 0.127);
}

double nightKey(std::optional<double> ev, const NightToneParams& p) {
    if (p.key) return *p.key;
    const double t = ev ? std::clamp((*ev - p.evDark) / (p.evBright - p.evDark), 0.0, 1.0) : 0.5;
    return p.keyDark + (p.keyBright - p.keyDark) * t;
}

double logAverage(const Image<float>& blockY, double delta) {
    double sum = 0;
    for (size_t i = 0; i < count(blockY); ++i) sum += std::log(delta + blockY.data()[i]);
    return std::exp(sum / double(count(blockY)));
}

double blackFloor(const Image<float>& blockY, double gain, const NightToneParams& params) {
    if (std::is_sorted(blockY.data(), blockY.data() + count(blockY)))
        return floorFromSorted(blockY.data(), count(blockY), gain, params);
    std::vector<float> sorted(blockY.data(), blockY.data() + count(blockY));
    std::sort(sorted.begin(), sorted.end());
    return floorFromSorted(sorted.data(), sorted.size(), gain, params);
}

Status nightGain(const Image<float>& rgb, const FrameMetadata& ref, const FinishParams& params,
                 MemoryBudget& budget, NightStats* stats) {
    auto blocks = Image<float>::allocate(budget, (rgb.width() + 7) / 8, (rgb.height() + 7) / 8);
    if (!blocks) return {StatusCode::kBudgetExceeded, "night luminance blocks exceed memory budget"};
    blockMeans(rgb, *blocks);
    NightStats s;
    s.logAverage = logAverage(*blocks);
    const auto& p = params.night;
    const size_t n = count(*blocks);
    float* data = blocks->data();
    std::sort(data, data + n);
    const double median = 0.5 * (double(data[(n - 1) / 2]) + data[n / 2]);
    s.ev = sceneEv(ref, median);
    s.key = nightKey(s.ev, p);
    s.keySource = p.key ? "given" : s.ev ? "ev" : "default";
    if (!s.ev && !p.key) s.warnings.push_back("no aperture: night key fixed at " + format(s.key));
    if (params.brightness) {
        s.brightnessGain = *params.brightness;
    } else if (params.brightnessRule == "logAverage") {
        const double raw = s.key / s.logAverage;
        s.brightnessGain = std::clamp(raw, 1.0, params.maxAutoGain);
        s.gainCapped = raw > params.maxAutoGain;
        if (s.gainCapped)
            s.warnings.push_back("night brightness limited: gain " + format(raw) + " capped at " + format(params.maxAutoGain));
    } else {
        s.brightnessGain = autoGain(rgb, params.maxAutoGain);
    }
    s.blackFloor = blackFloor(*blocks, s.brightnessGain, p);
    *stats = std::move(s);
    return {};
}

Status nightAdjust(const Image<float>& rgb, double gain, double floor, const NightToneParams& params,
                   MemoryBudget& budget, Image<float>* out) {
    auto adjusted = Image<float>::allocate(budget, rgb.width(), rgb.height(), 3);
    if (!adjusted) return {StatusCode::kBudgetExceeded, "night RGB exceeds memory budget"};
    auto taps = gaussianKernel(params.chromaSigma);
    Halide::Runtime::Buffer<float> kernel(taps.data(), int(taps.size()));
    Halide::Runtime::Buffer<float> input(const_cast<float*>(rgb.data()), rgb.width(), rgb.height(), 3);
    const int err = hl_night_adjust(input, float(gain), float(floor), float(params.shadowSatMin),
                                    float(params.shadowKnee), kernel, adjusted->buffer());
    if (err) return {StatusCode::kInternal, "hl_night_adjust failed (" + std::to_string(err) + ")"};
    *out = std::move(*adjusted);
    return {};
}

}  // namespace edgecam
