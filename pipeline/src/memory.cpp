#include "memory.h"

#include <algorithm>
#include <cstdint>

namespace edgecam {

void MemoryBudget::raisePeak(size_t value) {
    size_t p = peak_.load();
    while (value > p && !peak_.compare_exchange_weak(p, value)) {
    }
}

bool MemoryBudget::reserve(size_t bytes) {
    size_t cur = current_.load();
    for (;;) {
        if (bytes > limit_ || cur > limit_ - bytes) return false;
        if (current_.compare_exchange_weak(cur, cur + bytes)) {
            raisePeak(cur + bytes);
            return true;
        }
    }
}

void MemoryBudget::force(size_t bytes) { raisePeak(current_.fetch_add(bytes) + bytes); }

void MemoryBudget::release(size_t bytes) {
    size_t cur = current_.load();
    while (!current_.compare_exchange_weak(cur, cur >= bytes ? cur - bytes : 0)) {
    }
}

size_t estimateStageABytes(int width, int height, int frames) {
    const size_t P = size_t(width) * size_t(height);
    const size_t N = size_t(frames);
    const size_t tiles = (size_t(width) / 16 + 1) * (size_t(height) / 16 + 1);
    const size_t pyramid = 2 * 2 * (P / 4 + P / 16 + P / 256 + P / 4096);
    return 2 * N * P + pyramid + N * tiles * 8 + 4 * P;
}

size_t estimateStageBBytes(int width, int height, const ModeParams& params) {
    const size_t P = size_t(width) * size_t(height);
    const size_t cropW = size_t(width > 16 ? width - 16 : 0), cropH = size_t(height > 16 ? height - 16 : 0);
    const size_t out = 3 * cropW * cropH;
    size_t total = 4 * P + 12 * P + 4 * P + 16 * P * 4 / 3 + out;
    if (params.finish.night.enabled) total += 12 * P;   // adjusted planar RGB
    if (params.produceLinear) total += 2 * P;
    if (params.gainMap.enabled && params.gainMap.downscale >= 1) {   // M3 spec 6.4
        const size_t d = size_t(params.gainMap.downscale);
        total += ((cropW + d - 1) / d) * ((cropH + d - 1) / d);
    }
    return total;
}

namespace {

size_t ceilDiv(size_t a, size_t b) { return (a + b - 1) / b; }

}  // namespace

size_t pyramidBytes(int width, int height) {
    size_t w = size_t(width > 0 ? width : 0) / 2, h = size_t(height > 0 ? height : 0) / 2;   // L0
    size_t total = w * h;
    w = ceilDiv(w, 2), h = ceilDiv(h, 2);   // L1
    total += w * h;
    for (int level = 2; level < 4; ++level) {   // two steps of 2 each
        w = ceilDiv(ceilDiv(w, 2), 2);
        h = ceilDiv(ceilDiv(h, 2), 2);
        total += w * h;
    }
    return total * sizeof(uint16_t);
}

size_t pyramidBuildExtraBytes(int width, int height) {
    const size_t w1 = ceilDiv(size_t(width > 0 ? width : 0) / 2, 2), h1 = ceilDiv(size_t(height > 0 ? height : 0) / 2, 2);
    return ceilDiv(w1, 2) * ceilDiv(h1, 2) * sizeof(uint16_t);
}

size_t alignTransientBytes(int greyWidth, int greyHeight) {
    const size_t gw = size_t(greyWidth > 0 ? greyWidth : 0), gh = size_t(greyHeight > 0 ? greyHeight : 0);
    const size_t tiles0 = (gw / 8 + 1) * (gh / 8 + 1);
    size_t tiles = tiles0;
    size_t w = gw, h = gh;
    for (int level = 1; level < 4; ++level) {
        const int steps = level == 1 ? 1 : 2;   // L1 = L0 / 2, L2 = L1 / 4, L3 = L2 / 4
        for (int s = 0; s < steps; ++s) {
            w = ceilDiv(w, 2);
            h = ceilDiv(h, 2);
        }
        tiles += ceilDiv(w, 8) * ceilDiv(h, 8);
    }
    return 96 * tiles + 8 * tiles0;
}

size_t ratioSampleBytes(int width, int height) {
    const size_t qw = size_t(width > 0 ? width : 0) / 2, qh = size_t(height > 0 ? height : 0) / 2;
    return sizeof(double) * 4 * ceilDiv(qw, 2) * ceilDiv(qh, 2);
}

size_t estimateStageCBytes(int width, int height) {
    const size_t P = size_t(width) * size_t(height);
    const size_t field = (size_t(width) / 16 + 1) * (size_t(height) / 16 + 1) * 8;
    const size_t R = pyramidBytes(width, height);
    const size_t throughout = 4 * P + 2 * P + field;
    const size_t building = 2 * P + R + pyramidBuildExtraBytes(width, height);
    const size_t aligning = R + alignTransientBytes(width / 2, height / 2);
    const size_t alignPass = throughout + R + std::max(building, aligning);
    const size_t measure = throughout + R + ratioSampleBytes(width, height);
    const size_t fuse = throughout + 4 * P + size_t(3) * size_t(height / 2) * sizeof(int32_t);
    return std::max({alignPass, measure, fuse});
}

size_t estimateStageRBytes(int width, int height, int frames) {
    const size_t P = size_t(width) * size_t(height);
    return 2 * size_t(frames) * P + 2 * P;
}

PeakStages estimatePeakStages(int width, int height, int baseFrames, int longFrames, const ModeParams& params) {
    PeakStages s;
    s.a = estimateStageABytes(width, height, baseFrames + longFrames);
    const size_t pixels = size_t(width) * height;
    if (params.reconstruction == "superRes2x") {
        const size_t tiles = (width / 16 + 1) * size_t(height / 16 + 1);
        s.a += 12 * pixels + 12 * tiles * size_t(baseFrames);
    }
    if (params.reconstruction == "astro") s.a += pixels;
    s.b = estimateStageBBytes(width, height, params);
    s.c = longFrames > 0 && params.bracket.enabled ? estimateStageCBytes(width, height) : 0;
    if (params.blurRescue.enabled || params.referenceRule == ReferenceRule::kSharpestAll)
        s.r = estimateStageRBytes(width, height, baseFrames + longFrames);
    return s;
}

size_t estimatePeakBytes(int width, int height, int baseFrames, int longFrames, const ModeParams& params) {
    const PeakStages s = estimatePeakStages(width, height, baseFrames, longFrames, params);
    return std::max({s.a, s.b, s.c, s.r});
}

size_t estimatePeakBytes(int width, int height, int frames, const ModeParams& params) {
    return estimatePeakBytes(width, height, frames, 0, params);
}

int maxFramesWithinBudget(int width, int height, int longFrames, const ModeParams& params) {
    int best = 0;
    for (int n = 1; n <= 1024; ++n) {
        if (estimatePeakBytes(width, height, n, longFrames, params) > params.memoryBudgetBytes) break;
        best = n;
    }
    return best;
}

int maxFramesWithinBudget(int width, int height, const ModeParams& params) {
    return maxFramesWithinBudget(width, height, 0, params);
}

}  // namespace edgecam
