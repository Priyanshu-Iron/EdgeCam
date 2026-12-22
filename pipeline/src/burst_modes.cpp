#include "burst_modes.h"

#include <algorithm>
#include <cmath>
#include <future>
#include <numeric>

namespace edgecam {
namespace {

// Disjoint strips, bounded concurrency and no per-worker image copies.
template<class F> void rows(int height, F process) {
    const int workers = std::min(4, (height + 31) / 32);
    std::vector<std::future<void>> tasks;
    for (int i = 1; i < workers; ++i)
        tasks.push_back(std::async(std::launch::async, process, i * height / workers, (i + 1) * height / workers));
    process(0, height / workers);
    for (auto& t : tasks) t.get();
}

float bilinear(const uint16_t* data, int w, float x, float y) {
    const int i = int(x), j = int(y);
    const auto* a = data + j * w + i;
    const float u = x - i, v = y - j;
    return (1 - v) * (a[0] + u * (a[1] - a[0])) + v * (a[w] + u * (a[w + 1] - a[w]));
}

}  // namespace

// Iterative Lucas-Kanade on the quad-grey pyramid. Retain the integer estimate
// in flat regions. Regularisation stabilises the along-edge component.
Shift refineShift(const Image<uint16_t>& ref, const Image<uint16_t>& alt, int x, int y, int dx, int dy,
                  float noiseSigma) {
    const int w = ref.width(), h = ref.height();
    float u = float(dx), v = float(dy), mae = 0, energy = 0;
    const float floor = std::max(1.f, noiseSigma);
    for (int step = 0; step < 3; ++step) {
        float xx = 0, yy = 0, xy = 0, xe = 0, ye = 0, error = 0;
        int count = 0;
        for (int j = std::max(1, y - 7); j < std::min(y + 7, h - 1); ++j)
            for (int i = std::max(1, x - 7); i < std::min(x + 7, w - 1); ++i) {
                if (i + u < 0 || j + v < 0 || i + u >= w - 1 || j + v >= h - 1) continue;
                const auto* r = ref.data() + j * w + i;
                const float gx = (r[1] - r[-1]) * 0.5f, gy = (r[w] - r[-w]) * 0.5f;
                const float e = *r - bilinear(alt.data(), w, i + u, j + v);
                xx += gx * gx; yy += gy * gy; xy += gx * gy;
                xe += gx * e; ye += gy * e; error += std::abs(e);
                ++count;
            }
        if (count < 12) return {0, 0, 0};
        mae = error / count;
        energy = (xx + yy) / count;
        const float lambda = count * floor * floor;
        xx += lambda; yy += lambda;
        const float det = xx * yy - xy * xy;
        if (energy < 1.5f * floor * floor || !(det > 0)) break;
        u = std::clamp(u + (yy * xe - xy * ye) / det, dx - 0.85f, dx + 0.85f);
        v = std::clamp(v + (xx * ye - xy * xe) / det, dy - 0.85f, dy + 0.85f);
    }
    const float limit = 4 * floor + 0.6f * std::sqrt(energy);
    return {2 * u, 2 * v, std::clamp(2.f - mae / limit, 0.f, 1.f)};
}

namespace {

float shadingAt(const ShadingCalibration& s, float u, float v, int c) {
    const float x = u * (s.gridWidth - 1), y = v * (s.gridHeight - 1);
    const int i = int(x), j = int(y);
    const auto* p = s.gains.data() + (j * s.gridWidth + i) * 4 + c;
    const int stride = 4 * s.gridWidth;
    return (1 - (y - j)) * (p[0] + (x - i) * (p[4] - p[0])) +
           (y - j) * (p[stride] + (x - i) * (p[stride + 4] - p[stride]));
}

struct Tap { int offset, channel; float weight, black; };
struct Kernel { Tap taps[16]; int count = 0; float sum[3]{}; };

}  // namespace

// Direct 2x reconstruction of the central half-width/half-height field of view.
// Every observed Bayer sample contributes to its own colour. The 4x4 phase
// pattern repeats every two raw pixels, so compute the kernels once per tile.
Status superResolve(const BurstInput& b, const std::vector<std::vector<Shift>>& flow,
                    const std::vector<float>& weights, const ColourSetup& colour, const ShadingCalibration* shading,
                    double strength, double span, Image<float>& rgb, BurstStats& stats) {
    const int w = b.width, h = b.height, nx = w / 16 + 1;
    const size_t pixels = size_t(w) * h;
    if (!(span > 0) || !std::isfinite(span)) return {StatusCode::kInvalidInput, "invalid Super Res white level"};
    if (shading && (shading->gridWidth < 2 || shading->gridHeight < 2 ||
        shading->gains.size() != size_t(shading->gridWidth) * shading->gridHeight * 4))
        return {StatusCode::kInvalidInput, "invalid Super Res shading grid"};
    std::atomic<int> diverse{0};
    // Neighbouring 48-pixel patches overlap by 16 pixels. Complementary ramps
    // form a partition of unity even at the edges. Workers only write their own rows.
    if (w < 64 || h < 64) return {StatusCode::kInvalidInput, "Super Res needs at least 64x64 pixels"};
    const int bands = (h + 23) / 32 + 1, columns = (w + 23) / 32 + 1;
    auto feather = [](int k) { return std::min(1.f, (std::min(k, 47-k) + 0.5f) / 16); };
    std::fill_n(rgb.data(), 3 * pixels, 0.f);
    rows(h, [&](int start, int end) {
        std::vector<Kernel> kernels(flow.size() * 16);
        for (int band = 0; band < bands; ++band) for (int col = 0; col < columns; ++col) {
            const int top = 32 * band - 24, left = 32 * col - 24;
            if (top >= end || top + 48 <= start) continue;
            const float cx = w * 0.25f + left * 0.5f + 12, cy = h * 0.25f + top * 0.5f + 12;
            const int tx = std::min(w / 16, int(cx / 16 + 0.5f)), ty = std::min(h / 16, int(cy / 16 + 0.5f));
            const size_t tile = size_t(ty * nx + tx);
            int shifted = 0;
            for (const auto& f : flow) {
                const auto s = f[tile];
                if (s.quality > 0.5f && std::hypot(std::remainder(s.x, 2.f), std::remainder(s.y, 2.f)) > 0.35f) ++shifted;
            }
            if (shifted >= 2 && std::max(0, top) >= start) ++diverse;
            const float precision = shifted >= 2 ? 2.2f : 1.1f;
            float gains[4];
            for (int c = 0; c < 4; ++c) {
                const float g = shading ? shadingAt(*shading, std::min(0.99f, cx / w), std::min(0.99f, cy / h), c) : 1;
                gains[c] = float(colour.wbPerPosition[size_t(c)] * std::pow(g, strength) / span);
            }
            for (size_t f = 0; f < flow.size(); ++f) {
                const auto s = flow[f][tile];
                for (int k = 0; k < 16; ++k) {
                    auto& kernel = kernels[16 * f + k];
                    kernel = {};
                    if (s.quality <= 0) continue;
                    const float x = w * 0.25f + (left + k % 4) * 0.5f - 0.25f + s.x;
                    const float y = h * 0.25f + (top + k / 4) * 0.5f - 0.25f + s.y;
                    const int x0 = int(std::floor(x)) - 1, y0 = int(std::floor(y)) - 1;
                    if (x0 < 0 || y0 < 0 || x0 + 3 + (std::min(w - left, 48) - 1) / 4 * 2 >= w ||
                        y0 + 3 + (std::min(h - top, 48) - 1) / 4 * 2 >= h) continue;
                    for (int j = y0; j < y0 + 4; ++j) for (int i = x0; i < x0 + 4; ++i) {
                        const int p = (j & 1) * 2 + (i & 1), c = cfaColour(b.cfa, p);
                        const float r2 = (x - i) * (x - i) + (y - j) * (y - j);
                        const float weight = std::exp(-precision * r2) * s.quality * weights[f];
                        kernel.sum[c] += weight;
                        kernel.taps[kernel.count++] = {j * w + i, c, weight * gains[p], b.frames[f].blackLevel[size_t(p)]};
                    }
                }
            }
            for (int y = std::max(top, start); y < std::min(top + 48, end); ++y)
            for (int x = std::max(0, left); x < std::min(left + 48, w); ++x) {
                const float blend = feather(y - top) * feather(x - left);
                const int phase = (y % 4) * 4 + x % 4;
                const int offset = (y - top) / 4 * 2 * w + (x - left) / 4 * 2;
                float sum[3]{}, norm[3]{};
                for (size_t f = 0; f < flow.size(); ++f) {
                    const auto& kernel = kernels[f * 16 + phase];
                    const auto* src = b.pixels.data() + f * pixels + offset;
                    for (int i = 0; i < kernel.count; ++i) {
                        const auto& t = kernel.taps[i];
                        sum[t.channel] += t.weight * (src[t.offset] - t.black);
                    }
                    for (int c = 0; c < 3; ++c) norm[c] += kernel.sum[c];
                }
                for (int c = 0; c < 3; ++c) sum[c] /= std::max(1e-10f, norm[c]);
                for (int c = 0; c < 3; ++c) {
                    const auto* m = colour.ccm.data() + 3 * c;
                    rgb.data()[c * pixels + y * w + x] += blend * std::max(0.f, m[0] * sum[0] + m[1] * sum[1] + m[2] * sum[2]);
                }
            }
        }
    });
    stats.diverseFraction = double(diverse.load()) / (bands * columns);
    return {};
}

namespace {

struct Star { float x, y, flux; };
struct Transform { float dx = 0, dy = 0, angle = 0; bool matched = false; };

// Local maxima of quad means. Require neighbouring signal to reject isolated hot pixels.
std::vector<Star> stars(const BurstInput& b, int frame, float sigma, Image<float>& grey) {
    const int w = grey.width(), h = grey.height();
    const auto* raw = b.pixels.data() + size_t(frame) * b.width * b.height;
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        const auto* p = raw + 2 * (y * b.width + x);
        grey.data()[y * w + x] = (p[0] + p[1] + p[b.width] + p[b.width + 1]) * 0.25f;
    }
    std::vector<Star> result;
    auto brighter = [](Star a, Star b) { return a.flux > b.flux; };
    for (int y = 3; y < h - 3; ++y) for (int x = 3; x < w - 3; ++x) {
        const float* p = grey.data() + y * w + x;
        if (*p <= p[-1] || *p < p[1] || *p <= p[-w] || *p < p[w]) continue;
        const float bg = (p[-3] + p[3] + p[-3*w] + p[3*w]) * 0.25f;
        const float peak = *p - bg;
        if (peak < 6 * sigma) continue;
        float flux = 0, mx = 0, my = 0;
        for (int j = -1; j <= 1; ++j) for (int i = -1; i <= 1; ++i) {
            const float f = std::max(0.f, p[j * w + i] - bg - sigma);
            flux += f; mx += i * f; my += j * f;
        }
        if (flux < peak * 1.25f || flux > peak * 6.f) continue;
        Star star{2 * (x + mx / flux) + 0.5f, 2 * (y + my / flux) + 0.5f, flux};
        if (result.size() == 256) {
            if (star.flux <= result.front().flux) continue;
            std::pop_heap(result.begin(), result.end(), brighter);
            result.pop_back();
        }
        result.push_back(star);
        std::push_heap(result.begin(), result.end(), brighter);
    }
    return result;
}

// Small inter-frame motions on a tripod. Robustly fit translation and the first-order
// rotation about the frame centre, rejecting unmatched stars and transient lights.
Transform registerStars(const std::vector<Star>& ref, const std::vector<Star>& alt, float cx, float cy) {
    struct Pair { float x, y, dx, dy; };
    std::vector<Pair> pairs;
    for (auto a : ref) {
        float best = 12 * 12;
        const Star* match = nullptr;
        for (const auto& b : alt) {
            if (b.flux > 2 * a.flux || a.flux > 2 * b.flux) continue;
            const float d = (a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y);
            if (d < best) { best = d; match = &b; }
        }
        if (match) pairs.push_back({a.x - cx, a.y - cy, match->x - a.x, match->y - a.y});
    }
    if (pairs.size() < 4) return {};
    auto median = [&](bool horizontal) {
        std::vector<float> values;
        for (auto p : pairs) values.push_back(horizontal ? p.dx : p.dy);
        std::sort(values.begin(), values.end());
        return values[values.size() / 2];
    };
    Transform t{median(true), median(false), 0, true};
    for (float limit : {2.5f, 1.25f}) {
        double x = 0, y = 0, dx = 0, dy = 0, cross = 0, r2 = 0, n = 0;
        for (auto p : pairs) {
            if (std::hypot(p.dx - t.dx + t.angle * p.y, p.dy - t.dy - t.angle * p.x) > limit) continue;
            x += p.x; y += p.y; dx += p.dx; dy += p.dy;
            cross += p.x * p.dy - p.y * p.dx;
            r2 += p.x * p.x + p.y * p.y;
            ++n;
        }
        if (n < 4 || n < 0.4 * pairs.size()) return {};
        const double variance = r2 - (x*x + y*y) / n;
        t.angle = variance > 100 * n ? float((cross - (x*dy - y*dx) / n) / variance) : 0;
        if (std::abs(t.angle) > 0.01f) return {};
        t.dx = float((dx + t.angle * y) / n);
        t.dy = float((dy - t.angle * x) / n);
    }
    return t;
}

// Bilinear sampling on one Bayer plane, with edge replication.
float warp(const uint16_t* frame, int x, int y, int w, int h, const Transform& t) {
    if (!t.matched) return frame[y*w + x];
    const float u = std::clamp(float(x / 2) + (t.dx - t.angle * (y - h * 0.5f)) * 0.5f, 0.f, float(w/2 - 1));
    const float v = std::clamp(float(y / 2) + (t.dy + t.angle * (x - w * 0.5f)) * 0.5f, 0.f, float(h/2 - 1));
    const int i = std::min(int(u), w/2 - 2), j = std::min(int(v), h/2 - 2);
    const auto* p = frame + (2*j + y%2)*w + 2*i + x%2;
    const float a = p[0] + (u-i) * (p[2] - p[0]);
    const float b = p[2*w] + (u-i) * (p[2*w+2] - p[2*w]);
    return a + (v-j) * (b-a);
}

}  // namespace

Status stackSky(const BurstInput& b, int reference, const PlaneNoise& noise, MemoryBudget& budget,
                Image<float>& merged, BurstStats& stats) {
    const int w = b.width, h = b.height, count = int(b.frames.size());
    if (count < 3 || count > 15) return {StatusCode::kInvalidInput, "Astro requires 3 to 15 frames"};
    const size_t pixels = size_t(w) * h;
    auto grey = Image<float>::allocate(budget, w/2, h/2);
    if (!grey) return {StatusCode::kBudgetExceeded, "star detection exceeds memory budget"};
    const float sigma = std::max(0.5f, float(std::sqrt(pixelVariance(noise, 0, 1.0))) / 2);
    const auto ref = stars(b, reference, sigma, *grey);
    stats.referenceStars = int(ref.size());
    std::vector<Transform> transforms(count);
    for (int i = 0; i < count; ++i) if (i != reference) {
        transforms[i] = registerStars(ref, stars(b, i, sigma, *grey), w*0.5f, h*0.5f);
        if (transforms[i].matched) ++stats.registered;
    }
    rows(h, [&](int start, int end) {
        for (int y = start; y < end; ++y) for (int x = 0; x < w; ++x) {
            const int c = (y%2)*2 + x%2;
            float samples[15];
            for (int i = 0; i < count; ++i)
                samples[i] = warp(b.pixels.data() + pixels * i, x, y, w, h, transforms[i]) - b.frames[i].blackLevel[c];
            std::nth_element(samples, samples + count/2, samples + count);
            const float centre = samples[count/2];
            const float limit = 3.5f * std::sqrt(std::max(0.25f, float(pixelVariance(noise, c, std::max(0.f, centre)))));
            float sum = 0;
            int kept = 0;
            for (int i = 0; i < count; ++i) if (std::abs(samples[i] - centre) <= limit) {
                sum += samples[i]; ++kept;
            }
            merged.data()[y*w + x] = sum / kept;
        }
    });

    // Reuse the star-detection buffer one CFA plane at a time. Shrink the
    // residual in flat sky, retaining structure above the stack's noise floor.
    const int stride = w/2;
    for (int c = 0; c < 4; ++c) {
        float* plane = grey->data();
        float* origin = merged.data() + (c/2)*w + c%2;
        for (int y = 0; y < h/2; ++y) for (int x = 0; x < stride; ++x)
            plane[y*stride+x] = origin[2*y*w + 2*x];
        rows(h/2, [&](int start, int end) {
            for (int y = std::max(1, start); y < std::min(end, h/2-1); ++y) for (int x = 1; x < stride-1; ++x) {
                const float* p = plane + y*stride + x;
                float sum = 0, energy = 0;
                for (int j = -1; j <= 1; ++j) for (int i = -1; i <= 1; ++i) {
                    const float delta = p[j*stride+i] - *p;
                    sum += delta; energy += delta*delta;
                }
                const float mean = sum/9, variance = std::max(0.f, energy/9 - mean*mean);
                const float expected = float(pixelVariance(noise, c, *p + mean)) / count;
                const float smooth = std::clamp(expected / std::max(variance, 1e-6f), 0.f, 1.f);
                origin[2*y*w + 2*x] = *p + smooth * mean;
            }
        });
    }
    return {};
}

}  // namespace edgecam
