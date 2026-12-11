// Tone mapping, sharpening and 8-bit output (spec 6.6 steps 6 to 10): sRGB curve, auto gain, exposure fusion of two
// synthetic exposures (Mertens, Kautz and Van Reeth 2007, as in HDR+), unsharp mask on the encoded mean, crop and
// quantisation; PNG and JPEG writers.
#include <gtest/gtest.h>

#include <HalideBuffer.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <functional>
#include <iterator>
#include <optional>
#include <random>
#include <string>
#include <vector>

#include "edgecam/io.h"
#include "edgecam/pipeline.h"
#include "finish.h"
#include "hl_finish_output.h"
#include "hl_fusion_inputs.h"
#include "hl_pyr_down_f32.h"
#include "hl_pyr_up_f32.h"
#include "memory.h"

using namespace edgecam;

namespace {

constexpr size_t kBudget = size_t(256) << 20;

double srgb(double x) { return x <= 0.0031308 ? 12.92 * x : 1.055 * std::pow(x, 1 / 2.4) - 0.055; }

Image<float> makeRgb(MemoryBudget& budget, int w, int h, const std::function<float(int, int, int)>& f) {
    std::optional<Image<float>> img = Image<float>::allocate(budget, w, h, 3);
    EXPECT_TRUE(img.has_value());
    for (int c = 0; c < 3; ++c)
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) img->data()[(size_t(c) * size_t(h) + size_t(y)) * size_t(w) + size_t(x)] = f(x, y, c);
    return std::move(*img);
}

Image<float> greyRgb(MemoryBudget& budget, int w, int h, const std::function<float(int, int)>& f) {
    return makeRgb(budget, w, h, [&](int x, int y, int) { return f(x, y); });
}

// A smooth colour image with values in [0.1, 0.9].
Image<float> smoothRgb(MemoryBudget& budget, int w, int h, unsigned seed) {
    std::mt19937 rng(seed);
    std::uniform_real_distribution<double> phase(0, 6.283);
    std::array<double, 6> p{};
    for (double& v : p) v = phase(rng);
    return makeRgb(budget, w, h, [&](int x, int y, int c) {
        return float(0.5 + 0.25 * std::sin(0.11 * x + p[size_t(c)]) + 0.15 * std::cos(0.07 * y + p[size_t(c) + 3]));
    });
}

DngColorInfo crop(int x, int y, int w, int h) {
    DngColorInfo d;
    d.defaultCropOrigin = {x, y};
    d.defaultCropSize = {w, h};
    return d;
}

// gain 1 (fixed), no local tone mapping, no global contrast, no sharpening.
FinishParams neutralParams() {
    FinishParams p;
    p.brightness = 1.0;
    p.compression = 1.0;
    p.contrast = 0.0;
    p.sharpenAmount = 0.0;
    return p;
}

struct ToneRun {
    Status status;
    FinishedOutput out;
    double gain = 0;
};

ToneRun tone(Image<float>&& rgb, const DngColorInfo& dng, const FinishParams& p, MemoryBudget& budget) {
    ToneRun r;
    r.status = toneAndOutput(std::move(rgb), dng, p, budget, &r.out, &r.gain);
    return r;
}

int px(const FinishedOutput& o, int x, int y, int c) { return o.rgb[(size_t(y) * size_t(o.width) + size_t(x)) * 3 + size_t(c)]; }

std::vector<uint8_t> readFile(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    return std::vector<uint8_t>(std::istreambuf_iterator<char>(f), std::istreambuf_iterator<char>());
}

std::string tempPath(const std::string& name) {
    const std::filesystem::path dir = std::filesystem::temp_directory_path() / ("edgecam_tone_test_" + std::to_string(::getpid()));
    std::filesystem::create_directories(dir);
    return (dir / name).string();
}

// ---- Whole-image C++ reference of spec 6.6 steps 7 to 10 (plain loops, no strips, double precision) ----

using Plane = std::vector<double>;
struct Level {
    int w = 0, h = 0;
    Plane v;
    double at(int x, int y) const {   // edges repeated
        return v[size_t(std::clamp(y, 0, h - 1)) * size_t(w) + size_t(std::clamp(x, 0, w - 1))];
    }
};
constexpr double kTap[5] = {1 / 16.0, 4 / 16.0, 6 / 16.0, 4 / 16.0, 1 / 16.0};

Level refDown(const Level& in) {
    Level o{(in.w + 1) / 2, (in.h + 1) / 2, {}};
    o.v.resize(size_t(o.w) * size_t(o.h));
    for (int j = 0; j < o.h; ++j)
        for (int i = 0; i < o.w; ++i) {
            double s = 0;
            for (int b = 0; b < 5; ++b)
                for (int a = 0; a < 5; ++a) s += kTap[a] * kTap[b] * in.at(2 * i + a - 2, 2 * j + b - 2);
            o.v[size_t(j) * size_t(o.w) + size_t(i)] = s;
        }
    return o;
}

// Literal zero insertion of the edge-extended coarse level, the blur, times 4.
Level refUp(const Level& c, int w, int h) {
    auto floorHalf = [](int a) { return a >= 0 ? a / 2 : -((1 - a) / 2); };
    Level o{w, h, Plane(size_t(w) * size_t(h))};
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            double s = 0;
            for (int b = 0; b < 5; ++b)
                for (int a = 0; a < 5; ++a) {
                    const int u = x + a - 2, v = y + b - 2;
                    if ((u & 1) || (v & 1)) continue;
                    s += kTap[a] * kTap[b] * c.at(floorHalf(u), floorHalf(v));
                }
            o.v[size_t(y) * size_t(w) + size_t(x)] = 4 * s;
        }
    return o;
}

double srgbInv(double v) { return v <= 0.04045 ? v / 12.92 : std::pow((v + 0.055) / 1.055, 2.4); }

// rgb planar (x, y, c) float as given to toneAndOutput; returns interleaved 8-bit codes of the whole image.
std::vector<int> referenceOutput(const std::vector<float>& rgb, int w, int h, double gain, const FinishParams& p) {
    const size_t P = size_t(w) * size_t(h);
    Level s{w, h, Plane(P)}, l{w, h, Plane(P)}, wt{w, h, Plane(P)};
    Plane y(P);
    for (size_t i = 0; i < P; ++i) {
        y[i] = 0.2126 * rgb[i] + 0.7152 * rgb[P + i] + 0.0722 * rgb[2 * P + i];
        s.v[i] = srgb(std::clamp(gain * y[i], 0.0, 1.0));
        l.v[i] = srgb(std::clamp(p.compression * gain * y[i], 0.0, 1.0));
        const double ws = std::exp(-(s.v[i] - 0.5) * (s.v[i] - 0.5) / 0.08), wl = std::exp(-(l.v[i] - 0.5) * (l.v[i] - 0.5) / 0.08);
        wt.v[i] = ws / (ws + wl + 1e-6);
    }
    std::vector<Level> gs{s}, gl{l}, gw{wt};
    while (std::min(gs.back().w, gs.back().h) > 32) {
        gs.push_back(refDown(gs.back()));
        gl.push_back(refDown(gl.back()));
        gw.push_back(refDown(gw.back()));
    }
    const size_t top = gs.size() - 1;
    Level f = gs[top];
    for (size_t i = 0; i < f.v.size(); ++i) f.v[i] = gw[top].v[i] * gs[top].v[i] + (1 - gw[top].v[i]) * gl[top].v[i];
    for (size_t k = top; k-- > 0;) {
        const int lw = gs[k].w, lh = gs[k].h;
        const Level us = refUp(gs[k + 1], lw, lh), ul = refUp(gl[k + 1], lw, lh), uf = refUp(f, lw, lh);
        Level next{lw, lh, Plane(size_t(lw) * size_t(lh))};
        for (size_t i = 0; i < next.v.size(); ++i)
            next.v[i] = gw[k].v[i] * (gs[k].v[i] - us.v[i]) + (1 - gw[k].v[i]) * (gl[k].v[i] - ul.v[i]) + uf.v[i];
        f = next;
    }
    // Steps 7 (ratio), 8, 9, 10.
    std::array<Level, 3> t;
    Level lum{w, h, Plane(P)};
    for (int c = 0; c < 3; ++c) t[size_t(c)] = Level{w, h, Plane(P)};
    for (size_t i = 0; i < P; ++i) {
        const double r = srgbInv(std::clamp(f.v[i], 0.0, 1.0)) / std::max(gain * y[i], 1e-6);
        double sum = 0;
        for (int c = 0; c < 3; ++c) {
            const double e = srgb(std::clamp(double(rgb[size_t(c) * P + i]) * gain * r, 0.0, 1.0));
            sum += t[size_t(c)].v[i] = e + p.contrast * (3 * e * e - 2 * e * e * e - e);
        }
        lum.v[i] = sum / 3;
    }
    const int radius = int(std::ceil(3 * p.sharpenSigma));
    std::vector<double> k(size_t(2 * radius + 1));
    double ks = 0;
    for (int i = -radius; i <= radius; ++i) ks += k[size_t(i + radius)] = std::exp(-double(i) * i / (2 * p.sharpenSigma * p.sharpenSigma));
    for (double& v : k) v /= ks;
    std::vector<int> out(P * 3);
    for (int yy = 0; yy < h; ++yy)
        for (int x = 0; x < w; ++x) {
            double g = 0;
            for (int b = -radius; b <= radius; ++b)
                for (int a = -radius; a <= radius; ++a) g += k[size_t(a + radius)] * k[size_t(b + radius)] * lum.at(x + a, yy + b);
            const size_t i = size_t(yy) * size_t(w) + size_t(x);
            for (int c = 0; c < 3; ++c) {
                const double d = std::clamp(t[size_t(c)].v[i] + p.sharpenAmount * (lum.v[i] - g), 0.0, 1.0);
                out[i * 3 + size_t(c)] = int(std::floor(255 * d + 0.5));
            }
        }
    return out;
}

// Largest |difference| between the pipeline's output and the reference.
int worstDiff(const FinishedOutput& o, const std::vector<int>& ref) {
    int worst = 0;
    for (size_t i = 0; i < ref.size(); ++i) worst = std::max(worst, std::abs(int(o.rgb[i]) - ref[i]));
    return worst;
}

}  // namespace

TEST(Tone, SrgbCurve) {
    const std::array<float, 5> lin = {0.f, 0.0031308f, 0.18f, 0.5f, 1.f};
    const std::array<double, 5> enc = {0.0, 0.04045, 0.4614, 0.7354, 1.0};
    Halide::Runtime::Buffer<float> rgb(5, 1, 3), y(5, 1), s(5, 1), l(5, 1), w(5, 1);
    for (int c = 0; c < 3; ++c)
        for (int i = 0; i < 5; ++i) rgb(i, 0, c) = lin[size_t(i)];
    ASSERT_EQ(hl_fusion_inputs(rgb, 1.f, 1.f, y, s, l, w), 0);
    for (int i = 0; i < 5; ++i) {
        SCOPED_TRACE(i);
        EXPECT_NEAR(y(i, 0), lin[size_t(i)], 1e-6);   // 0.2126 + 0.7152 + 0.0722 = 1
        EXPECT_NEAR(s(i, 0), enc[size_t(i)], i == 1 ? 1e-5 : 1e-4);
        EXPECT_NEAR(l(i, 0), s(i, 0), 1e-7);           // compression 1: both exposures equal
        EXPECT_NEAR(w(i, 0), 0.5, 1e-5);               // equal exposures share the weight
    }
}

TEST(Tone, FusionInputsWeights) {
    // Y = 0.01, gain 2, compression 4: short = srgb(0.02), long = srgb(0.08); Mertens weights, sigma 0.2.
    Halide::Runtime::Buffer<float> rgb(3, 2, 3), y(3, 2), s(3, 2), l(3, 2), w(3, 2);
    rgb.fill(0.01f);
    ASSERT_EQ(hl_fusion_inputs(rgb, 2.f, 4.f, y, s, l, w), 0);
    const double se = srgb(0.02), le = srgb(0.08);
    const double ws = std::exp(-(se - 0.5) * (se - 0.5) / 0.08), wl = std::exp(-(le - 0.5) * (le - 0.5) / 0.08);
    EXPECT_NEAR(s(1, 1), se, 1e-5);
    EXPECT_NEAR(l(1, 1), le, 1e-5);
    EXPECT_NEAR(w(1, 1), ws / (ws + wl + 1e-6), 1e-5);
    // Bright: gain 1, Y = 0.9, compression 4 clips the long exposure at 1.
    rgb.fill(0.9f);
    ASSERT_EQ(hl_fusion_inputs(rgb, 1.f, 4.f, y, s, l, w), 0);
    EXPECT_NEAR(l(0, 0), 1.0, 1e-6);
}

TEST(Tone, PyramidMatchesReference) {
    const double k[5] = {1 / 16.0, 4 / 16.0, 6 / 16.0, 4 / 16.0, 1 / 16.0};
    std::mt19937 rng(7);
    std::uniform_real_distribution<float> u(0.f, 1.f);
    for (auto [w, h] : {std::array<int, 2>{37, 23}, std::array<int, 2>{40, 32}}) {
        SCOPED_TRACE(std::to_string(w) + "x" + std::to_string(h));
        Halide::Runtime::Buffer<float> in(w, h);
        in.for_each_value([&](float& v) { v = u(rng); });
        const int cw = (w + 1) / 2, ch = (h + 1) / 2;
        Halide::Runtime::Buffer<float> down(cw, ch);
        ASSERT_EQ(hl_pyr_down_f32(in, down), 0);
        auto cl = [](int i, int n) { return std::min(std::max(i, 0), n - 1); };
        for (int j = 0; j < ch; ++j)
            for (int i = 0; i < cw; ++i) {
                double s = 0;
                for (int b = 0; b < 5; ++b)
                    for (int a = 0; a < 5; ++a) s += k[a] * k[b] * in(cl(2 * i + a - 2, w), cl(2 * j + b - 2, h));
                ASSERT_NEAR(down(i, j), s, 1e-5) << i << "," << j;
            }
        // Up: zero insertion of the edge-extended coarse image, the same blur, times 4; target size given.
        Halide::Runtime::Buffer<float> up(w, h);
        ASSERT_EQ(hl_pyr_up_f32(down, up), 0);
        auto floorDiv = [](int a) { return a >= 0 ? a / 2 : -((1 - a) / 2); };
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                double s = 0;
                for (int b = 0; b < 5; ++b)
                    for (int a = 0; a < 5; ++a) {
                        const int u2 = x + a - 2, v2 = y + b - 2;
                        if ((u2 & 1) || (v2 & 1)) continue;
                        s += k[a] * k[b] * down(cl(floorDiv(u2), cw), cl(floorDiv(v2), ch));
                    }
                ASSERT_NEAR(up(x, y), 4 * s, 1e-5) << x << "," << y;
            }
    }
}

TEST(Tone, AutoGain) {
    MemoryBudget budget(kBudget);
    EXPECT_NEAR(autoGain(greyRgb(budget, 64, 48, [](int, int) { return 0.045f; }), 8.0), 4.0, 1e-5);
    EXPECT_NEAR(autoGain(greyRgb(budget, 64, 48, [](int, int) { return 0.5f; }), 8.0), 1.0, 1e-12);
    EXPECT_NEAR(autoGain(greyRgb(budget, 64, 48, [](int, int) { return 0.001f; }), 8.0), 8.0, 1e-12);
    EXPECT_NEAR(autoGain(greyRgb(budget, 64, 48, [](int, int) { return 0.001f; }), 5.0), 5.0, 1e-12);
    // The median of 8x8 block means, not the mean: a quarter of the blocks bright does not move it.
    EXPECT_NEAR(autoGain(greyRgb(budget, 64, 48, [](int x, int) { return x < 16 ? 0.9f : 0.045f; }), 8.0), 4.0, 1e-5);
}

TEST(Tone, CompressionOneIsNeutral) {
    MemoryBudget budget(kBudget);
    const int w = 96, h = 80;
    Image<float> rgb = smoothRgb(budget, w, h, 3);
    std::vector<float> copy(rgb.data(), rgb.data() + size_t(w) * h * 3);
    const ToneRun r = tone(std::move(rgb), DngColorInfo{}, neutralParams(), budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    ASSERT_EQ(r.out.width, w);
    ASSERT_EQ(r.out.height, h);
    ASSERT_EQ(r.out.rgb.size(), size_t(w) * h * 3);
    EXPECT_EQ(r.gain, 1.0);
    int worst = 0;
    for (int c = 0; c < 3; ++c)
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                const double v = std::clamp(double(copy[(size_t(c) * h + size_t(y)) * w + size_t(x)]), 0.0, 1.0);
                const int expected = int(std::lround(255 * srgb(v)));
                worst = std::max(worst, std::abs(px(r.out, x, y, c) - expected));
            }
    EXPECT_LE(worst, 1);
}

TEST(Tone, CompressionLiftsShadows) {
    // Highlights barely move while shadows lift. Analytic value of the highlight change (spec 6.6 step 7, gain 1, Y = 0.9):
    // short = srgb(0.9) = 0.9547, long = srgb(clamp(4 x 0.9)) = 1; Mertens weights (sigma 0.2)
    // ws = exp(-(0.9547 - 0.5)^2 / 0.08) = 0.0755, wl = exp(-0.5^2 / 0.08) = 0.0439, W = ws / (ws + wl) = 0.632;
    // F = 0.632 x 0.9547 + 0.368 x 1 = 0.9714, so 255 x (0.9714 - 0.9547) = 4.3 codes before the contrast curve (its
    // slope there, 1 + 0.2 (6x - 6x^2 - 1) = 0.85, makes it about 3.6). Bound: 4.3 plus rounding = 5.
    // At Y = 0.01: short = srgb(0.01) = 0.0999, long = srgb(0.04) = 0.2207, W = 0.264, F = 0.1888: about 22 codes.
    const int w = 1024, h = 64;
    auto rampY = [&](int x) { return 0.002 + (0.9 - 0.002) * x / (w - 1); };
    auto run = [&](double compression) {
        MemoryBudget budget(kBudget);
        FinishParams p = neutralParams();
        p.contrast = FinishParams{}.contrast;   // the default 0.2
        p.compression = compression;
        ToneRun r = tone(greyRgb(budget, w, h, [&](int x, int) { return float(rampY(x)); }), DngColorInfo{}, p, budget);
        EXPECT_TRUE(r.status.ok()) << r.status.message;
        return r.out;
    };
    const FinishedOutput one = run(1), four = run(4);
    ASSERT_EQ(one.rgb.size(), four.rgb.size());
    int xDark = 0;
    for (int x = 0; x < w; ++x)
        if (std::abs(rampY(x) - 0.01) < std::abs(rampY(xDark) - 0.01)) xDark = x;
    const int yMid = h / 2;
    for (int c = 0; c < 3; ++c) {
        const int lift = px(four, xDark, yMid, c) - px(one, xDark, yMid, c);
        const int highlight = std::abs(px(four, w - 1, yMid, c) - px(one, w - 1, yMid, c));
        EXPECT_GE(lift, 20) << "Y 0.01, channel " << c;
        EXPECT_LE(highlight, 5) << "Y 0.9, channel " << c;
        EXPECT_GE(lift, 4 * highlight) << "channel " << c;
    }
}

TEST(Tone, LumaMatchesGeneratorBitExactly) {
    std::mt19937 rng(21);
    std::uniform_real_distribution<float> u(0.f, 1.5f);
    Halide::Runtime::Buffer<float> rgb(29, 17, 3), y(29, 17), s(29, 17), l(29, 17), w(29, 17);
    rgb.for_each_value([&](float& v) { v = u(rng); });
    ASSERT_EQ(hl_fusion_inputs(rgb, 1.f, 1.f, y, s, l, w), 0);
    for (int j = 0; j < 17; ++j)
        for (int i = 0; i < 29; ++i) {
            const float cpp = linearLuma(rgb(i, j, 0), rgb(i, j, 1), rgb(i, j, 2));
            uint32_t a, b;
            std::memcpy(&a, &cpp, 4);
            std::memcpy(&b, &y(i, j), 4);
            ASSERT_EQ(a, b) << i << "," << j << ": " << cpp << " vs " << y(i, j);
        }
}

TEST(Tone, SharpenLeavesFlatAlone) {
    const int w = 64, h = 48;
    auto run = [&](const std::function<float(int, int)>& f, double amount) {
        MemoryBudget budget(kBudget);
        FinishParams p = neutralParams();
        p.sharpenAmount = amount;
        ToneRun r = tone(greyRgb(budget, w, h, f), DngColorInfo{}, p, budget);
        EXPECT_TRUE(r.status.ok()) << r.status.message;
        return r.out;
    };
    auto flat = [](int, int) { return 0.2f; };
    EXPECT_EQ(run(flat, 0.3).rgb, run(flat, 0.0).rgb);

    auto step = [](int x, int) { return x < 32 ? 0.05f : 0.4f; };
    const FinishedOutput plain = run(step, 0.0), sharp = run(step, 0.3);
    for (int c = 0; c < 3; ++c) {
        EXPECT_EQ(px(plain, 31, 20, c), px(plain, 10, 20, c));   // no overshoot without sharpening
        EXPECT_EQ(px(plain, 32, 20, c), px(plain, 54, 20, c));
        EXPECT_LT(px(sharp, 31, 20, c), px(sharp, 10, 20, c)) << "dark side undershoots";
        EXPECT_GT(px(sharp, 32, 20, c), px(sharp, 54, 20, c)) << "bright side overshoots";
        EXPECT_EQ(px(sharp, 10, 20, c), px(plain, 10, 20, c));   // far from the edge: unchanged
        EXPECT_EQ(px(sharp, 54, 20, c), px(plain, 54, 20, c));
    }
}

TEST(Tone, CropAndSize) {
    const int w = 64, h = 48;
    MemoryBudget budget(kBudget);
    const FinishParams p;   // defaults: auto gain, compression 4, contrast 0.2, sharpening 0.3
    const ToneRun full = tone(smoothRgb(budget, w, h, 11), DngColorInfo{}, p, budget);
    const ToneRun cropped = tone(smoothRgb(budget, w, h, 11), crop(8, 8, 48, 32), p, budget);
    ASSERT_TRUE(full.status.ok()) << full.status.message;
    ASSERT_TRUE(cropped.status.ok()) << cropped.status.message;
    EXPECT_EQ(cropped.out.width, 48);
    EXPECT_EQ(cropped.out.height, 32);
    ASSERT_EQ(cropped.out.rgb.size(), size_t(48) * 32 * 3);
    EXPECT_EQ(full.gain, cropped.gain);
    for (int c = 0; c < 3; ++c) EXPECT_EQ(px(cropped.out, 0, 0, c), px(full.out, 8, 8, c));
    for (int y = 0; y < 32; ++y)
        for (int x = 0; x < 48; ++x)
            for (int c = 0; c < 3; ++c) ASSERT_EQ(px(cropped.out, x, y, c), px(full.out, x + 8, y + 8, c)) << x << "," << y;
}

TEST(Tone, GainRecordedAndApplied) {
    MemoryBudget budget(kBudget);
    FinishParams p = neutralParams();
    p.brightness.reset();   // auto: 0.18 / 0.045 = 4
    const ToneRun r = tone(greyRgb(budget, 64, 48, [](int, int) { return 0.045f; }), DngColorInfo{}, p, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    EXPECT_NEAR(r.gain, 4.0, 1e-5);
    EXPECT_NEAR(px(r.out, 20, 20, 1), 255 * srgb(0.18), 1.0);
}

TEST(Tone, TrackedPeakWithinStageBEstimate) {
    const int w = 1024, h = 768;
    const size_t P = size_t(w) * h;
    ModeParams mode;
    MemoryBudget budget(kBudget);
    const ToneRun r = tone(smoothRgb(budget, w, h, 5), crop(8, 8, w - 16, h - 16), mode.finish, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    // Stage B less the caller's buffers (merged Bayer 4P, linear output 2P): linear RGB, Y, fusion, 8-bit output.
    const size_t toneShare = estimateStageBBytes(w, h, mode) - 4 * P - 2 * P;
    EXPECT_LE(budget.peak(), toneShare);
    EXPECT_EQ(budget.current(), 0u);   // rgb and every working buffer released
}

// Ruling P4: the overload with gain map parameters gives the M2 output unchanged, plus the gain map computed while Y and
// the 8-bit output are alive (ceil(crop / downscale), from the full-size pre-gain Y at the crop). Everything is released.
TEST(Tone, GainMapOverload) {
    const int w = 256, h = 192;
    FinishParams p;   // auto gain, so the gain map's L uses the gain the finish chose
    MemoryBudget budget(kBudget);
    const ToneRun m2 = tone(smoothRgb(budget, w, h, 3), crop(8, 8, w - 16, h - 16), p, budget);
    ASSERT_TRUE(m2.status.ok()) << m2.status.message;

    GainMapParams gm;
    ToneOutput o;
    MemoryBudget budget2(kBudget);
    Image<float> rgb = smoothRgb(budget2, w, h, 3);
    const Status s = toneAndOutput(std::move(rgb), crop(8, 8, w - 16, h - 16), p, gm, budget2, &o);
    ASSERT_TRUE(s.ok()) << s.message;
    EXPECT_EQ(o.gainUsed, m2.gain);
    EXPECT_TRUE(o.finished.rgb == m2.out.rgb);
    EXPECT_EQ(o.finished.width, w - 16);
    ASSERT_TRUE(o.gainMap.has_value());
    EXPECT_EQ(o.gainMap->width, (w - 16 + 3) / 4);
    EXPECT_EQ(o.gainMap->height, (h - 16 + 3) / 4);
    EXPECT_EQ(o.gainMap->ratioMax, gm.maxBoost);
    EXPECT_GE(o.gainMapMs, 0.0);
    EXPECT_EQ(budget2.current(), 0u);
    ModeParams mode;
    const size_t P = size_t(w) * h;
    EXPECT_LE(budget2.peak(), estimateStageBBytes(w, h, mode) - 4 * P - 2 * P);

    // Disabled: no gain map and the same output.
    gm.enabled = false;
    ToneOutput off;
    Image<float> rgb2 = smoothRgb(budget2, w, h, 3);
    ASSERT_TRUE(toneAndOutput(std::move(rgb2), crop(8, 8, w - 16, h - 16), p, gm, budget2, &off).ok());
    EXPECT_FALSE(off.gainMap.has_value());
    EXPECT_EQ(off.gainMapMs, 0.0);
    EXPECT_TRUE(off.finished.rgb == m2.out.rgb);
}

TEST(Tone, BudgetExceededRefuses) {
    const int w = 256, h = 192;
    MemoryBudget budget(size_t(w) * h * 12 + size_t(w) * h * 8);   // the linear RGB and little else
    const ToneRun r = tone(smoothRgb(budget, w, h, 1), DngColorInfo{}, FinishParams{}, budget);
    EXPECT_EQ(r.status.code, StatusCode::kBudgetExceeded) << r.status.message;
    EXPECT_TRUE(r.out.rgb.empty());
    EXPECT_EQ(budget.current(), 0u);
}

TEST(Tone, RefusesBadInput) {
    auto code = [](const FinishParams& p, const DngColorInfo& d) {
        MemoryBudget budget(kBudget);
        return tone(smoothRgb(budget, 64, 48, 2), d, p, budget).status.code;
    };
    FinishParams p;
    EXPECT_EQ(code(p, crop(8, 8, 60, 32)), StatusCode::kInvalidInput);   // crop beyond the image
    EXPECT_EQ(code(p, crop(-1, 0, 8, 8)), StatusCode::kInvalidInput);
    p.sharpenSigma = 2.0;   // radius 6: more than 9 taps
    EXPECT_EQ(code(p, DngColorInfo{}), StatusCode::kInvalidInput);
    p = FinishParams{};
    p.sharpenSigma = 0;
    EXPECT_EQ(code(p, DngColorInfo{}), StatusCode::kInvalidInput);
    p = FinishParams{};
    p.compression = 0.5;
    EXPECT_EQ(code(p, DngColorInfo{}), StatusCode::kInvalidInput);
    p = FinishParams{};
    p.brightness = -1;
    EXPECT_EQ(code(p, DngColorInfo{}), StatusCode::kInvalidInput);
    p = FinishParams{};
    p.maxAutoGain = 0.5;
    EXPECT_EQ(code(p, DngColorInfo{}), StatusCode::kInvalidInput);
    p = FinishParams{};
    p.sharpenAmount = std::nan("");
    EXPECT_EQ(code(p, DngColorInfo{}), StatusCode::kInvalidInput);
    MemoryBudget budget(kBudget);
    std::optional<Image<float>> one = Image<float>::allocate(budget, 64, 48, 1);
    ASSERT_TRUE(one.has_value());
    EXPECT_EQ(tone(std::move(*one), DngColorInfo{}, FinishParams{}, budget).status.code, StatusCode::kInvalidInput);
}

TEST(Tone, PngAndJpegWritten) {
    FinishedOutput img;
    img.width = 37;
    img.height = 23;
    img.rgb.resize(size_t(37) * 23 * 3);
    for (size_t i = 0; i < img.rgb.size(); ++i) img.rgb[i] = uint8_t((i * 7) & 0xFF);
    const std::string png = tempPath("t.png"), jpg = tempPath("t.jpg");
    ASSERT_TRUE(writePng(png, img).ok());
    ASSERT_TRUE(writeJpeg(jpg, img, 95).ok());
    const std::vector<uint8_t> p = readFile(png), j = readFile(jpg);
    ASSERT_GE(p.size(), 24u);
    const std::array<uint8_t, 8> sig = {0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    EXPECT_TRUE(std::equal(sig.begin(), sig.end(), p.begin()));
    EXPECT_EQ(std::string(p.begin() + 12, p.begin() + 16), "IHDR");
    auto be32 = [&](size_t o) { return (uint32_t(p[o]) << 24) | (uint32_t(p[o + 1]) << 16) | (uint32_t(p[o + 2]) << 8) | p[o + 3]; };
    EXPECT_EQ(be32(16), 37u);
    EXPECT_EQ(be32(20), 23u);
    ASSERT_GE(j.size(), 2u);
    EXPECT_EQ(j[0], 0xFF);
    EXPECT_EQ(j[1], 0xD8);
}

TEST(Tone, WritersRefuseBadInput) {
    FinishedOutput img;
    img.width = 4;
    img.height = 4;
    img.rgb.resize(10);   // not 4 x 4 x 3
    EXPECT_EQ(writePng(tempPath("bad.png"), img).code, StatusCode::kInvalidInput);
    img.rgb.resize(48);
    EXPECT_EQ(writeJpeg(tempPath("bad.jpg"), img, 0).code, StatusCode::kInvalidInput);
    EXPECT_EQ(writeJpeg(tempPath("bad.jpg"), img, 101).code, StatusCode::kInvalidInput);
    const Status s = writePng("/nonexistent-edgecam-dir/x.png", img);
    EXPECT_EQ(s.code, StatusCode::kInternal);   // a file that cannot be written is not bad input (spec 9: exit 1)
    EXPECT_NE(s.message.find("/nonexistent-edgecam-dir/x.png"), std::string::npos);
}

TEST(Tone, StripFusionMatchesWholeImageReference) {
    // Textured in both x and y, taller than several 32-row strips at levels 0 and 1, compression 4: short != long, so
    // a wrong strip offset or row in up(G_{k+1}) does not cancel (it does with compression 1).
    const int w = 200, h = 150;
    MemoryBudget budget(kBudget);
    Image<float> rgb = makeRgb(budget, w, h, [](int x, int y, int c) {
        const double base = 0.004 + 0.6 * (0.5 + 0.5 * std::sin(0.13 * x + 0.4 * c) * std::cos(0.21 * y - 0.3 * c));
        return float(base * (y < 75 ? 1.0 : 0.15) * (1.0 + 0.2 * ((x / 7 + y / 5) % 2)));
    });
    const std::vector<float> copy(rgb.data(), rgb.data() + size_t(w) * h * 3);
    FinishParams p;
    p.brightness = 1.5;
    p.compression = 4;
    p.contrast = 0.2;
    p.sharpenAmount = 0.3;
    const ToneRun r = tone(std::move(rgb), DngColorInfo{}, p, budget);
    ASSERT_TRUE(r.status.ok()) << r.status.message;
    EXPECT_LE(worstDiff(r.out, referenceOutput(copy, w, h, 1.5, p)), 1);
}

TEST(Tone, RoundsHalfUp) {
    // hl_finish_output alone, set up so the quantiser sees an exact k + 0.5: r = 1 exactly (Y equals srgb_inverse(F) on
    // the linear segment), contrast and sharpening 0, so d = 12.92 x. Search x with fl(fl(12.92 x) 255) == k + 0.5.
    const float fusedV = 0.04f, yV = fusedV * (1.f / 12.92f);
    std::optional<std::pair<float, int>> found;   // x, k
    for (int k : {2, 4, 6, 8, 0}) {               // even k: half-to-even would give k, truncation k, half-up k + 1
        const float target = (float(k) + 0.5f) / (255.f * 12.92f);
        float x = target;
        for (int i = 0; i < 64 && !found; ++i, x = std::nextafter(x, 1.f)) {
            const float d = 12.92f * x;
            if (d * 255.f == float(k) + 0.5f) found = std::make_pair(x, k);
        }
        x = target;
        for (int i = 0; i < 64 && !found; ++i, x = std::nextafter(x, 0.f)) {
            const float d = 12.92f * x;
            if (d * 255.f == float(k) + 0.5f) found = std::make_pair(x, k);
        }
        if (found) break;
    }
    ASSERT_TRUE(found.has_value()) << "no float input lands exactly on a half code";
    Halide::Runtime::Buffer<float> rgb(1, 1, 3), y(1, 1), fused(1, 1), kernel(1);
    rgb.fill(found->first);
    y.fill(yV);
    fused.fill(fusedV);
    kernel.fill(1.f);
    std::vector<uint8_t> px3(3);
    auto out = Halide::Runtime::Buffer<uint8_t>::make_interleaved(px3.data(), 1, 1, 3);
    ASSERT_EQ(hl_finish_output(rgb, y, fused, 1.f, 0.f, 0.f, kernel, 0, 0, 1, 1, out), 0);
    for (int c = 0; c < 3; ++c) EXPECT_EQ(int(px3[size_t(c)]), found->second + 1) << "k = " << found->second;
}

TEST(Tone, SharpenColourEdgeIsLumaOnly) {
    // A colour step: sharpening adds amount (L - gauss L) of the encoded mean to every channel alike (spec 6.6 step 9),
    // so channel differences are unchanged; magnitudes against the whole-image reference.
    const int w = 64, h = 48;
    auto edge = [](int x, int, int c) {
        static constexpr float kDark[3] = {0.06f, 0.03f, 0.015f}, kBright[3] = {0.25f, 0.4f, 0.55f};
        return x < 32 ? kDark[c] : kBright[c];
    };
    auto run = [&](double amount, std::vector<float>* copy) {
        MemoryBudget budget(kBudget);
        FinishParams p = neutralParams();
        p.sharpenAmount = amount;
        Image<float> rgb = makeRgb(budget, w, h, edge);
        if (copy) copy->assign(rgb.data(), rgb.data() + size_t(w) * h * 3);
        ToneRun r = tone(std::move(rgb), DngColorInfo{}, p, budget);
        EXPECT_TRUE(r.status.ok()) << r.status.message;
        return r.out;
    };
    std::vector<float> copy;
    const FinishedOutput plain = run(0.0, nullptr), sharp = run(0.3, &copy);
    FinishParams p = neutralParams();
    p.sharpenAmount = 0.3;
    EXPECT_LE(worstDiff(sharp, referenceOutput(copy, w, h, 1.0, p)), 1);
    // Overshoot magnitude next to the edge, from the reference's L - gauss(L): clearly more than a code.
    const int under = px(plain, 31, 20, 1) - px(sharp, 31, 20, 1), over = px(sharp, 32, 20, 1) - px(plain, 32, 20, 1);
    EXPECT_GE(under, 3);
    EXPECT_GE(over, 3);
    for (int x : {29, 30, 31, 32, 33, 34}) {
        const int dR = px(sharp, x, 20, 0) - px(plain, x, 20, 0), dG = px(sharp, x, 20, 1) - px(plain, x, 20, 1),
                  dB = px(sharp, x, 20, 2) - px(plain, x, 20, 2);
        EXPECT_LE(std::abs(dR - dG), 1) << x;   // the same delta on each channel (quantisation aside)
        EXPECT_LE(std::abs(dB - dG), 1) << x;
    }
}

TEST(Tone, ContrastCurveMonotone) {
    // x + c (3x^2 - 2x^3 - x) has slope 1 + c (6x - 6x^2 - 1), between 1 - c and 1 + c / 2 on [0, 1]: monotone exactly
    // for c in [-2, 1]. Outside that the curve folds over and is refused.
    const int w = 256, h = 8;
    for (double c : {-2.0, -0.5, 0.0, 0.2, 1.0}) {
        MemoryBudget budget(kBudget);
        FinishParams p = neutralParams();
        p.contrast = c;
        ToneRun r = tone(greyRgb(budget, w, h, [&](int x, int) { return float(x) / (w - 1); }), DngColorInfo{}, p, budget);
        ASSERT_TRUE(r.status.ok()) << r.status.message;
        for (int x = 1; x < w; ++x) ASSERT_GE(px(r.out, x, 4, 1), px(r.out, x - 1, 4, 1)) << "contrast " << c << " at " << x;
        EXPECT_EQ(px(r.out, 0, 4, 1), 0);
        EXPECT_EQ(px(r.out, w - 1, 4, 1), 255);
    }
    for (double c : {1.01, -2.01}) {
        MemoryBudget budget(kBudget);
        FinishParams p = neutralParams();
        p.contrast = c;
        EXPECT_EQ(tone(greyRgb(budget, 16, 16, [](int, int) { return 0.2f; }), DngColorInfo{}, p, budget).status.code,
                  StatusCode::kInvalidInput)
            << c;
    }
}
