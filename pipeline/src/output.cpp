#include "edgecam/output.h"

#include <algorithm>
#include <cmath>
#include <cstddef>

namespace edgecam {

namespace {

bool validAngle(int d) { return d == 0 || d == 90 || d == 180 || d == 270; }

// Calls copy(output index, input index) for every pixel of a w x h input rotated clockwise by degrees (a valid angle).
template <class Copy>
void rotate(int w, int h, int degrees, Copy copy) {
    const int ow = degrees == 90 || degrees == 270 ? h : w;
    const int oh = degrees == 90 || degrees == 270 ? w : h;
    for (int y = 0; y < oh; ++y)
        for (int x = 0; x < ow; ++x) {
            int sx = x, sy = y;
            switch (degrees) {
                case 90: sx = y; sy = h - 1 - x; break;
                case 180: sx = w - 1 - x; sy = h - 1 - y; break;
                case 270: sx = w - 1 - y; sy = x; break;
                default: break;
            }
            copy(size_t(y) * size_t(ow) + size_t(x), size_t(sy) * size_t(w) + size_t(sx));
        }
}

}  // namespace

RgbaImage toRotatedRgba(const FinishedOutput& image, int degreesClockwise) {
    RgbaImage out;
    const int w = image.width, h = image.height;
    if (!validAngle(degreesClockwise) || w <= 0 || h <= 0 || image.rgb.size() != size_t(w) * size_t(h) * 3) return out;
    const bool swap = degreesClockwise == 90 || degreesClockwise == 270;
    out.width = swap ? h : w;
    out.height = swap ? w : h;
    out.rgba.resize(size_t(w) * size_t(h) * 4);
    const uint8_t* src = image.rgb.data();
    uint8_t* dst = out.rgba.data();
    rotate(w, h, degreesClockwise, [&](size_t o, size_t i) {
        dst[4 * o] = src[3 * i];
        dst[4 * o + 1] = src[3 * i + 1];
        dst[4 * o + 2] = src[3 * i + 2];
        dst[4 * o + 3] = 255;
    });
    return out;
}

GainMapOutput rotateGainMap(const GainMapOutput& map, int degreesClockwise) {
    GainMapOutput out = map;
    out.values.clear();
    out.width = out.height = 0;
    const int w = map.width, h = map.height;
    if (!validAngle(degreesClockwise) || w <= 0 || h <= 0 || map.values.size() != size_t(w) * size_t(h)) {
        out.values.shrink_to_fit();
        return out;
    }
    const bool swap = degreesClockwise == 90 || degreesClockwise == 270;
    out.width = swap ? h : w;
    out.height = swap ? w : h;
    out.values.resize(map.values.size());
    rotate(w, h, degreesClockwise, [&](size_t o, size_t i) { out.values[o] = map.values[i]; });
    return out;
}

uint8_t gainMapValue(double sceneL, double sdrS, double maxBoost, double epsilon) {
    if (!(maxBoost > 1)) return 0;
    const double ratio = std::clamp((sceneL + epsilon) / (sdrS + epsilon), 1.0, maxBoost);   // NaN -> no boost below
    if (!std::isfinite(ratio)) return 0;
    const double v = 255.0 * std::log2(ratio) / std::log2(maxBoost);
    return uint8_t(std::clamp(std::round(v), 0.0, 255.0));   // std::round: half away from zero
}

}  // namespace edgecam
