#include "reference.h"

#include <algorithm>

namespace edgecam {

double sharpness(const Image<uint16_t>& grey) {
    const int w = grey.width(), h = grey.height();
    if (w <= 0 || h <= 0) return 0.0;
    const int u0 = w / 4, u1 = u0 + std::max(w / 2, 1);
    const int v0 = h / 4, v1 = v0 + std::max(h / 2, 1);
    const uint16_t* g = grey.data();
    double sum = 0.0;
    for (int v = v0; v < v1; ++v) {
        const uint16_t* row = g + size_t(v) * w;
        const uint16_t* next = g + size_t(std::min(v + 1, h - 1)) * w;
        for (int u = u0; u < u1; ++u) {
            const double c = row[u];
            const double dx = double(row[std::min(u + 1, w - 1)]) - c;
            const double dy = double(next[u]) - c;
            sum += dx * dx + dy * dy;
        }
    }
    return sum / (double(u1 - u0) * double(v1 - v0));
}

int chooseReference(const std::vector<double>& sharpnessOfFirstFrames) {
    int best = -1;
    for (size_t i = 0; i < sharpnessOfFirstFrames.size(); ++i) {
        if (best < 0 || sharpnessOfFirstFrames[i] > sharpnessOfFirstFrames[size_t(best)]) best = int(i);
    }
    return best;
}

}  // namespace edgecam
