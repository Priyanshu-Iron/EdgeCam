#include "memory.h"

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
    const size_t out = 3 * size_t(width > 16 ? width - 16 : 0) * size_t(height > 16 ? height - 16 : 0);
    size_t total = 4 * P + 12 * P + 4 * P + 16 * P * 4 / 3 + out;
    if (params.produceLinear) total += 2 * P;
    return total;
}

size_t estimatePeakBytes(int width, int height, int frames, const ModeParams& params) {
    const size_t a = estimateStageABytes(width, height, frames);
    const size_t b = estimateStageBBytes(width, height, params);
    return a > b ? a : b;
}

int maxFramesWithinBudget(int width, int height, const ModeParams& params) {
    int best = 0;
    for (int n = 1; n <= 1024; ++n) {
        if (estimatePeakBytes(width, height, n, params) > params.memoryBudgetBytes) break;
        best = n;
    }
    return best;
}

}  // namespace edgecam
