#include "hot_pixels.h"

#include <algorithm>
#include <array>
#include <cstddef>

namespace edgecam {

namespace {

int neighbour(int v, int delta, int size) {
    int n = v + delta;
    if (n < 0 || n >= size) n = v - delta;       // mirror to the opposite same-colour neighbour
    if (n < 0 || n >= size) n = v;               // image smaller than 3 samples along this axis
    return n;
}

}  // namespace

int correctHotPixels(const std::vector<HotPixel>& hot, int width, int height, int frames, uint16_t* pixels) {
    if (pixels == nullptr || width <= 0 || height <= 0 || frames <= 0) return 0;
    int corrected = 0;
    for (const HotPixel& h : hot) {
        if (h.x < width && h.y < height) ++corrected;
    }
    const size_t frameSize = static_cast<size_t>(width) * static_cast<size_t>(height);
    std::vector<uint16_t> replacement(hot.size());
    for (int f = 0; f < frames; ++f) {
        uint16_t* frame = pixels + static_cast<size_t>(f) * frameSize;
        for (size_t i = 0; i < hot.size(); ++i) {
            const int x = hot[i].x, y = hot[i].y;
            if (x >= width || y >= height) continue;
            const std::array<uint16_t, 4> v{
                frame[static_cast<size_t>(y) * width + neighbour(x, -2, width)],
                frame[static_cast<size_t>(y) * width + neighbour(x, 2, width)],
                frame[static_cast<size_t>(neighbour(y, -2, height)) * width + x],
                frame[static_cast<size_t>(neighbour(y, 2, height)) * width + x]};
            std::array<uint16_t, 4> s = v;
            std::sort(s.begin(), s.end());
            replacement[i] = static_cast<uint16_t>((static_cast<int>(s[1]) + s[2] + 1) / 2);
        }
        for (size_t i = 0; i < hot.size(); ++i) {
            if (hot[i].x >= width || hot[i].y >= height) continue;
            frame[static_cast<size_t>(hot[i].y) * width + hot[i].x] = replacement[i];
        }
    }
    return corrected;
}

}  // namespace edgecam
