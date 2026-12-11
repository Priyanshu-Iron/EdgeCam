// Frequency-domain merge (spec section 6.5): the 16-point DFT, identity on one, identical and shifted identical
// frames (borders included), noise reduction, no ghosting, the noise shape's effect, the spatial step's mean,
// agreement of the merge's spectra with M1's noise shape bins (M1 spec 6.5), and determinism.
#include <HalideBuffer.h>
#include <gtest/gtest.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstring>
#include <optional>
#include <random>
#include <vector>

#include "align.h"
#include "edgecam/pipeline.h"
#include "hl_test_dft16.h"
#include "memory.h"
#include "merge.h"
#include "noise_model.h"
#include "synthetic.h"

using namespace edgecam;
using edgecam::testing::makeSyntheticBurst;
using edgecam::testing::SyntheticBurst;
using edgecam::testing::SyntheticSpec;

namespace {

constexpr size_t kBudget = size_t(512) << 20;
constexpr float kBlack = 64.f;

PlaneNoise noiseModel(double a, double b, std::array<double, 8> shape = {1, 1, 1, 1, 1, 1, 1, 1}) {
    PlaneNoise n;
    n.a = {a, a, a, a};
    n.b = {b, b, b, b};
    n.shape = shape;
    return n;
}

MergeParams params(double temporal, double spatial) {
    MergeParams p;
    p.temporalStrength = temporal;
    p.spatialStrength = spatial;
    return p;
}

// Per-frame merge weights of 1: the M2 merge (M4 spec 6.5).
std::vector<float> ones(const BurstInput& in) { return std::vector<float>(in.frames.size(), 1.0f); }

std::vector<AlignmentField> zeroFields(const BurstInput& in) {
    return std::vector<AlignmentField>(in.frames.size(), zeroField(in.width / 2, in.height / 2));
}

// Every tile of every frame's field set to that frame's grey offset.
std::vector<AlignmentField> uniformFields(const BurstInput& in, const std::vector<std::array<int, 2>>& greyOffsets) {
    std::vector<AlignmentField> f = zeroFields(in);
    for (size_t n = 0; n < f.size(); ++n) {
        const size_t plane = size_t(f[n].tilesX) * f[n].tilesY;
        for (size_t t = 0; t < plane; ++t) {
            f[n].offsets[t] = int16_t(greyOffsets[n][0]);
            f[n].offsets[plane + t] = int16_t(greyOffsets[n][1]);
        }
    }
    return f;
}

std::vector<float> merge(const BurstInput& in, const std::vector<AlignmentField>& fields, int ref, const PlaneNoise& noise,
                         const MergeParams& p) {
    MemoryBudget budget(kBudget);
    std::optional<Image<float>> out = Image<float>::allocate(budget, in.width, in.height);
    EXPECT_TRUE(out.has_value());
    if (!out) return {};
    const Status s = mergeFrames(in, fields, ref, noise, p, ones(in), &*out);   // weights 1 = M2 (M4 Task 5)
    EXPECT_TRUE(s.ok()) << s.message;
    return std::vector<float>(out->data(), out->data() + size_t(in.width) * in.height);
}

// Frame n of the burst as float DN above black.
std::vector<float> frameAboveBlack(const BurstInput& in, int n) {
    const size_t size = size_t(in.width) * in.height;
    std::vector<float> f(size);
    for (size_t k = 0; k < size; ++k) f[k] = float(in.pixels[size * n + k]) - kBlack;
    return f;
}

// A burst with the synthetic metadata and pixels round(black + value(n, x, y) + noise of variance a * value + b).
template <class F>
BurstInput customBurst(int width, int height, int frames, double a, double b, bool noise, uint32_t seed, F value) {
    SyntheticSpec spec;
    spec.width = width;
    spec.height = height;
    spec.frames = frames;
    spec.noise = false;
    BurstInput in = makeSyntheticBurst(spec).input;
    std::mt19937 rng(seed);
    std::normal_distribution<double> gauss(0.0, 1.0);
    for (int n = 0; n < frames; ++n)
        for (int y = 0; y < height; ++y)
            for (int x = 0; x < width; ++x) {
                const double s = value(n, x, y);
                double v = s;
                if (noise) v += std::sqrt(std::max(0.0, a * s + b)) * gauss(rng);
                in.pixels[(size_t(n) * height + y) * width + x] = uint16_t(std::lround(std::clamp(kBlack + v, 0.0, 1023.0)));
            }
    return in;
}

double maxAbsDiff(const std::vector<float>& a, const std::vector<float>& b) {
    double m = 0;
    for (size_t k = 0; k < a.size(); ++k) m = std::max(m, std::abs(double(a[k]) - double(b[k])));
    return m;
}

// Variance over raw pixels at least `margin` raw pixels from every edge.
double interiorVariance(const std::vector<float>& img, int w, int h, int margin) {
    double sum = 0, sum2 = 0;
    size_t n = 0;
    for (int y = margin; y < h - margin; ++y)
        for (int x = margin; x < w - margin; ++x) {
            const double v = img[size_t(y) * w + x];
            sum += v;
            sum2 += v * v;
            ++n;
        }
    const double mean = sum / double(n);
    return sum2 / double(n) - mean * mean;
}

// ---- Reference noise shape, M1 spec 6.5, written independently of the generators ----

double window(int t) { return 0.5 - 0.5 * std::cos(2 * M_PI * (t + 0.5) / 16); }

int radialBin(int kx, int ky) {
    const int sx = kx >= 8 ? kx - 16 : kx, sy = ky >= 8 ? ky - 16 : ky;
    const int r2 = sx * sx + sy * sy;
    int j = 0;
    for (int t = 1; t <= 7; ++t) j += r2 >= 2 * t * t;
    return j;
}

// Mean power per radial bin of a set of 16x16 spectra (power[t][ky * 16 + kx]).
std::array<double, 8> binnedPower(const std::vector<std::array<double, 256>>& power) {
    std::array<double, 8> sum{}, count{};
    for (const auto& p : power)
        for (int ky = 0; ky < 16; ++ky)
            for (int kx = 0; kx < 16; ++kx) {
                sum[size_t(radialBin(kx, ky))] += p[size_t(ky) * 16 + kx];
                count[size_t(radialBin(kx, ky))] += 1;
            }
    for (int j = 0; j < 8; ++j) sum[size_t(j)] /= count[size_t(j)];
    return sum;
}

double sumW2Squared() {
    double s = 0;
    for (int t = 0; t < 16; ++t) s += window(t) * window(t);
    return s * s;   // 36
}

// M1's noise_shape: tile mean removed, window, DFT, |.|^2 per bin / (sum w^2)^2 / sigma^2 (mean-removed variance).
std::array<double, 8> m1NoiseShape(const std::vector<std::array<float, 256>>& tiles) {
    std::vector<std::array<double, 256>> power;
    double sigma2 = 0;
    for (const auto& tile : tiles) {
        double mean = 0;
        for (float v : tile) mean += v;
        mean /= 256;
        std::array<double, 256> r{};
        for (int k = 0; k < 256; ++k) {
            r[size_t(k)] = tile[size_t(k)] - mean;
            sigma2 += r[size_t(k)] * r[size_t(k)];
        }
        // DFT along x of each windowed row, then along y (separable, double precision).
        std::array<std::complex<double>, 256> rows{};
        for (int v = 0; v < 16; ++v)
            for (int kx = 0; kx < 16; ++kx)
                for (int u = 0; u < 16; ++u)
                    rows[size_t(v) * 16 + kx] +=
                        window(u) * window(v) * r[size_t(v) * 16 + u] * std::polar(1.0, -2 * M_PI * double(kx * u) / 16);
        std::array<double, 256> p{};
        for (int ky = 0; ky < 16; ++ky)
            for (int kx = 0; kx < 16; ++kx) {
                std::complex<double> acc = 0;
                for (int v = 0; v < 16; ++v) acc += rows[size_t(v) * 16 + kx] * std::polar(1.0, -2 * M_PI * double(ky * v) / 16);
                p[size_t(ky) * 16 + kx] = std::norm(acc);
            }
        power.push_back(p);
    }
    sigma2 /= double(tiles.size()) * 256;
    std::array<double, 8> shape = binnedPower(power);
    for (double& s : shape) s /= sumW2Squared() * sigma2;
    return shape;
}

double meanRemovedVariance(const std::vector<std::array<float, 256>>& tiles) {
    double s2 = 0;
    for (const auto& tile : tiles) {
        double mean = 0;
        for (float v : tile) mean += v;
        mean /= 256;
        for (float v : tile) s2 += (v - mean) * (v - mean);
    }
    return s2 / (double(tiles.size()) * 256);
}

struct Dft16Result {
    std::vector<float> roundtrip;                          // 16 x 16 x T
    std::vector<float> spectrum, mergeSpectrum;            // 16 x 16 x 2 x T: (kx, ky, re/im, tile)
};

Dft16Result runDft16(const std::vector<std::array<float, 256>>& tiles) {
    const int count = int(tiles.size());
    Halide::Runtime::Buffer<float> in(16, 16, count);
    for (int t = 0; t < count; ++t)
        for (int v = 0; v < 16; ++v)
            for (int u = 0; u < 16; ++u) in(u, v, t) = tiles[size_t(t)][size_t(v) * 16 + u];
    Halide::Runtime::Buffer<float> round(16, 16, count), spec(16, 16, 2, count), mspec(16, 16, 2, count);
    EXPECT_EQ(hl_test_dft16(in, round, spec, mspec), 0);
    Dft16Result r;
    r.roundtrip.assign(round.data(), round.data() + round.number_of_elements());
    r.spectrum.assign(spec.data(), spec.data() + spec.number_of_elements());
    r.mergeSpectrum.assign(mspec.data(), mspec.data() + mspec.number_of_elements());
    return r;
}

std::vector<std::array<double, 256>> powerOf(const std::vector<float>& spectra, size_t count) {
    std::vector<std::array<double, 256>> out(count);
    for (size_t t = 0; t < count; ++t)
        for (size_t k = 0; k < 256; ++k) {
            const double re = spectra[t * 512 + k], im = spectra[t * 512 + 256 + k];
            out[t][k] = re * re + im * im;
        }
    return out;
}

// Non-overlapping 16x16 tiles of a size x size plane of noise, white or filtered by [1, 2, 1] / 4 along x (wrapping).
std::vector<std::array<float, 256>> noiseTiles(int size, bool correlated, uint32_t seed) {
    std::mt19937 rng(seed);
    std::normal_distribution<double> gauss(0.0, 3.0);
    std::vector<double> plane(size_t(size) * size);
    for (double& v : plane) v = gauss(rng);
    if (correlated) {
        std::vector<double> f(plane.size());
        for (int y = 0; y < size; ++y)
            for (int x = 0; x < size; ++x)
                f[size_t(y) * size + x] = (plane[size_t(y) * size + (x + size - 1) % size] + 2 * plane[size_t(y) * size + x] +
                                           plane[size_t(y) * size + (x + 1) % size]) / 4;
        plane = f;
    }
    std::vector<std::array<float, 256>> tiles;
    for (int ty = 0; ty < size / 16; ++ty)
        for (int tx = 0; tx < size / 16; ++tx) {
            std::array<float, 256> t{};
            for (int v = 0; v < 16; ++v)
                for (int u = 0; u < 16; ++u) t[size_t(v) * 16 + u] = float(plane[size_t(ty * 16 + v) * size + tx * 16 + u]);
            tiles.push_back(t);
        }
    return tiles;
}

}  // namespace

TEST(Dft, RoundTrip) {
    std::mt19937 rng(7);
    std::uniform_real_distribution<float> uni(-1000.f, 1000.f);
    std::vector<std::array<float, 256>> tiles(40);
    for (auto& t : tiles)
        for (float& v : t) v = uni(rng);
    // Tile 40: a delta at (0, 0). Tile 41: cos(2 pi 3 u / 16) along x.
    std::array<float, 256> delta{};
    delta[0] = 1.f;
    tiles.push_back(delta);
    std::array<float, 256> wave{};
    for (int v = 0; v < 16; ++v)
        for (int u = 0; u < 16; ++u) wave[size_t(v) * 16 + u] = float(std::cos(2 * M_PI * 3 * u / 16));
    tiles.push_back(wave);

    const Dft16Result r = runDft16(tiles);
    for (size_t t = 0; t < tiles.size(); ++t)
        for (size_t k = 0; k < 256; ++k) ASSERT_NEAR(r.roundtrip[t * 256 + k], tiles[t][k], 1e-3) << "tile " << t << " sample " << k;

    const size_t d = 40 * 512, c = 41 * 512;
    for (size_t k = 0; k < 256; ++k) {
        EXPECT_NEAR(r.spectrum[d + k], 1.f, 1e-6) << "delta re at " << k;
        EXPECT_NEAR(r.spectrum[d + 256 + k], 0.f, 1e-6) << "delta im at " << k;
    }
    for (int ky = 0; ky < 16; ++ky)
        for (int kx = 0; kx < 16; ++kx) {
            const size_t k = size_t(ky) * 16 + kx;
            const double mag = std::hypot(r.spectrum[c + k], r.spectrum[c + 256 + k]);
            if (ky == 0 && (kx == 3 || kx == 13)) EXPECT_NEAR(mag, 128.0, 1e-3) << "kx " << kx;
            else EXPECT_LT(mag, 1e-3) << "kx " << kx << " ky " << ky;
        }
}

TEST(Merge, SingleFrameIsIdentity) {
    // 256x192 (planes a multiple of 8) and 100x70 (50x35 planes: the last tiles run past the alignment grid).
    for (const auto size : {std::array<int, 2>{256, 192}, std::array<int, 2>{100, 70}}) {
        SyntheticSpec spec;
        spec.width = size[0];
        spec.height = size[1];
        spec.frames = 1;
        spec.textured = true;
        const SyntheticBurst b = makeSyntheticBurst(spec);
        const std::vector<float> m = merge(b.input, zeroFields(b.input), 0, noiseModel(0.5, 4), params(8, 0));
        const std::vector<float> ref = frameAboveBlack(b.input, 0);
        ASSERT_EQ(m.size(), ref.size());
        for (int y = 0; y < size[1]; ++y)
            for (int x = 0; x < size[0]; ++x)
                ASSERT_NEAR(m[size_t(y) * size[0] + x], ref[size_t(y) * size[0] + x], 1e-3)
                    << size[0] << "x" << size[1] << " at (" << x << ", " << y << ")";
    }
}

TEST(Merge, IdenticalFramesAreIdentity) {
    SyntheticSpec spec;
    spec.frames = 6;
    spec.textured = true;
    SyntheticBurst b = makeSyntheticBurst(spec);
    const size_t size = size_t(spec.width) * spec.height;
    for (int n = 1; n < 6; ++n) std::copy_n(b.input.pixels.begin(), size, b.input.pixels.begin() + ptrdiff_t(size * n));
    for (int ref : {0, 3}) {
        const std::vector<float> m = merge(b.input, zeroFields(b.input), ref, noiseModel(0.5, 4), params(8, 0));
        EXPECT_LE(maxAbsDiff(m, frameAboveBlack(b.input, 0)), 1e-3) << "reference " << ref;
    }
}

TEST(Merge, ShiftedIdenticalFramesAreIdentity) {
    SyntheticSpec spec;
    spec.frames = 6;
    spec.textured = true;
    spec.noise = false;
    spec.shiftsRaw = {{0, 0}, {2, 0}, {0, 2}, {-2, 4}, {4, -2}, {6, 6}};
    const SyntheticBurst b = makeSyntheticBurst(spec);
    std::vector<std::array<int, 2>> grey;
    for (const auto& s : spec.shiftsRaw) grey.push_back({s[0] / 2, s[1] / 2});
    const std::vector<float> m = merge(b.input, uniformFields(b.input, grey), 0, noiseModel(0.5, 4), params(8, 0));
    const std::vector<float> ref = frameAboveBlack(b.input, 0);
    // Interior: every tile touching the pixel reads inside the image in every frame (tiles reach 16 plane pixels
    // around a pixel, offsets up to 3): 48 raw pixels from each edge.
    int checked = 0;
    for (int y = 48; y < spec.height - 48; ++y)
        for (int x = 48; x < spec.width - 48; ++x) {
            ASSERT_NEAR(m[size_t(y) * spec.width + x], ref[size_t(y) * spec.width + x], 1e-2) << "at (" << x << ", " << y << ")";
            ++checked;
        }
    EXPECT_GT(checked, 10000);
}

TEST(Merge, NoiseVarianceDrops) {
    const BurstInput in = customBurst(256, 192, 8, 0.5, 4, true, 11, [](int, int, int) { return 200.0; });
    const PlaneNoise noise = noiseModel(0.5, 4);
    const double single = interiorVariance(frameAboveBlack(in, 0), 256, 192, 32);
    const double off = interiorVariance(merge(in, zeroFields(in), 0, noise, params(8, 0)), 256, 192, 32) / single;
    const double on = interiorVariance(merge(in, zeroFields(in), 0, noise, MergeParams{}), 256, 192, 32) / single;
    EXPECT_GE(off, 0.125);
    EXPECT_LE(off, 0.25);
    EXPECT_LT(on, off);
}

TEST(Merge, NoGhosting) {
    // A 40x40 region 300 DN brighter than a flat 200 DN, at raw x0 + 20 n in frame n; alignment fields all zero.
    const int x0 = 40, y0 = 76;
    auto clean = [&](int n, int x, int y) {
        const bool in = x >= x0 + 20 * n && x < x0 + 20 * n + 40 && y >= y0 && y < y0 + 40;
        return in ? 500.0 : 200.0;
    };
    const BurstInput in = customBurst(256, 192, 6, 0.5, 4, true, 5, clean);
    const std::vector<float> m = merge(in, zeroFields(in), 0, noiseModel(0.5, 4), MergeParams{});
    double mergedErr = 0, averageErr = 0;
    for (int y = y0; y < y0 + 40; ++y)
        for (int x = x0; x < x0 + 40; ++x) {
            double avg = 0;
            for (int n = 0; n < 6; ++n) avg += double(in.pixels[(size_t(n) * 192 + y) * 256 + x]) - kBlack;
            avg /= 6;
            mergedErr += std::abs(m[size_t(y) * 256 + x] - clean(0, x, y));
            averageErr += std::abs(avg - clean(0, x, y));
        }
    EXPECT_GT(averageErr, 0);
    EXPECT_LT(mergedErr, 0.25 * averageErr) << "merged MAE " << mergedErr / 1600 << ", average MAE " << averageErr / 1600;
}

TEST(Merge, ShapeChangesShrinkage) {
    // Reference flat 200 DN; the alternate adds a low-frequency wave, 4 DN at a 32 plane-pixel period along x, phased
    // so that each 16-pixel block below has a mean of +-8 / pi DN.
    const BurstInput in = customBurst(256, 192, 2, 0.5, 4, false, 1, [](int n, int x, int) {
        return n == 0 ? 200.0 : 200.0 + 4.0 * std::sin(2 * M_PI * (x / 2 + 0.5) / 32.0);
    });
    // Low-pass content: the mean of merged - reference over 32x32 raw blocks (16x16 per plane), interior blocks only.
    auto lowPassDistance = [&](const std::vector<float>& m) {
        const std::vector<float> ref = frameAboveBlack(in, 0);
        double total = 0;
        int blocks = 0;
        for (int by = 1; by < 192 / 32 - 1; ++by)
            for (int bx = 1; bx < 256 / 32 - 1; ++bx) {
                for (int p = 0; p < 4; ++p) {
                    double s = 0;
                    for (int y = by * 32 + p / 2; y < by * 32 + 32; y += 2)
                        for (int x = bx * 32 + p % 2; x < bx * 32 + 32; x += 2) s += m[size_t(y) * 256 + x] - ref[size_t(y) * 256 + x];
                    total += std::abs(s / 256);
                    ++blocks;
                }
            }
        return total / blocks;
    };
    const double flat = lowPassDistance(merge(in, zeroFields(in), 0, noiseModel(0.5, 4), params(8, 0)));
    const double shaped = lowPassDistance(merge(in, zeroFields(in), 0, noiseModel(0.5, 4, {8, 1, 1, 1, 1, 1, 1, 1}), params(8, 0)));
    // Plain average of the two frames: half the wave.
    std::vector<float> avg = frameAboveBlack(in, 0);
    const std::vector<float> alt = frameAboveBlack(in, 1);
    for (size_t k = 0; k < avg.size(); ++k) avg[k] = 0.5f * (avg[k] + alt[k]);
    const double average = lowPassDistance(avg);
    ASSERT_GT(average, 0.5);
    // Spec 6.5: A = |D|^2 / (|D|^2 + c N(k)). More noise expected at low frequencies (shape[0] = 8) makes A smaller
    // there, so those differences are pulled less towards the reference: the result moves towards the plain average.
    EXPECT_LT(flat, shaped);
    EXPECT_LT(flat, 0.75 * average);
    EXPECT_GT(shaped, 0.75 * average);
    EXPECT_LE(shaped, average * 1.0001);
}

// The frequency path's radial bin lookup (spec 6.5 step 3, M1 spec 6.5): frequency k = (kx, ky) of a 16-point tile uses
// noiseShape bin j with 2 j^2 <= kx^2 + ky^2 < 2 (j + 1)^2 (7 from 98 up). The alternate differs from a flat reference
// by one plane wave of k cycles per 16 plane pixels (zero mean over every tile, so the tile-mean path sees nothing).
// With a tiny shape everywhere the shrinkage keeps the reference; a huge value in one bin makes that bin's coefficients
// average (A -> 0). Only the bins of k and of its window leakage (k +- 1 per axis, both signs) may move the result.
TEST(Merge, RadialBinLookup) {
    auto binOf = [](int kx, int ky) {   // independent of the generator: floor(sqrt(r^2 / 2)), at most 7
        return std::min(7, int(std::floor(std::sqrt((kx * kx + ky * ky) / 2.0) + 1e-9)));
    };
    auto wrap = [](int k) { return ((k + 8) % 16 + 16) % 16 - 8; };   // into -8..7
    const std::array<std::array<int, 2>, 8> probes = {{{1, 0}, {2, 1}, {3, 1}, {4, 2}, {5, 3}, {6, 4}, {7, 5}, {7, 7}}};
    for (int j = 0; j < 8; ++j) ASSERT_EQ(binOf(probes[size_t(j)][0], probes[size_t(j)][1]), j);
    const int w = 256, h = 192;
    for (const auto& k : probes) {
        const BurstInput in = customBurst(w, h, 2, 0.5, 4, false, 1, [&](int n, int x, int y) {
            return n == 0 ? 200.0 : 200.0 + 20.0 * std::cos(2 * M_PI * (k[0] * (x / 2) + k[1] * (y / 2)) / 16.0);
        });
        const std::vector<float> ref = frameAboveBlack(in, 0), alt = frameAboveBlack(in, 1);
        std::array<bool, 8> touched{};
        for (int sign : {-1, 1})
            for (int dy = -1; dy <= 1; ++dy)
                for (int dx = -1; dx <= 1; ++dx) touched[size_t(binOf(wrap(sign * k[0] + dx), wrap(sign * k[1] + dy)))] = true;
        for (int hot = 0; hot < 8; ++hot) {
            std::array<double, 8> shape;
            shape.fill(1e-5);
            shape[size_t(hot)] = 1e5;
            const std::vector<float> m = merge(in, zeroFields(in), 0, noiseModel(0.5, 4, shape), params(8, 0));
            // Fraction of the alternate's difference that reached the output, over the interior.
            double num = 0, den = 0;
            for (int y = 32; y < h - 32; ++y)
                for (int x = 32; x < w - 32; ++x) {
                    const size_t i = size_t(y) * w + x;
                    num += std::pow(m[i] - ref[i], 2);
                    den += std::pow(alt[i] - ref[i], 2);
                }
            const double moved = std::sqrt(num / den);
            if (hot == binOf(k[0], k[1])) {
                EXPECT_GT(moved, 0.2) << "k (" << k[0] << ", " << k[1] << "), its own bin " << hot;
            } else if (!touched[size_t(hot)]) {
                EXPECT_LT(moved, 0.03) << "k (" << k[0] << ", " << k[1] << "), bin " << hot;
            }
        }
    }
}

TEST(Merge, DefaultSpatialStepKeepsFlatMean) {
    const BurstInput in = customBurst(256, 192, 1, 0.5, 4, true, 3, [](int, int, int) { return 200.0; });
    const std::vector<float> m = merge(in, zeroFields(in), 0, noiseModel(0.5, 4), MergeParams{});
    const std::vector<float> ref = frameAboveBlack(in, 0);
    double dm = 0;
    for (size_t k = 0; k < m.size(); ++k) dm += double(m[k]) - double(ref[k]);
    EXPECT_LT(std::abs(dm / double(m.size())), 0.1);
}

TEST(Merge, SpectrumBinsMatchNoiseShape) {
    // The merge's forward transform (hl_test_dft16's mergeSpectrum, the same Halide code as hl_merge: tile mean
    // removed, window, DFT) binned and normalised as M1 spec 6.5 gives M1's noise shape exactly, so shape bin j means
    // the same coefficients in the calibration and in the merge.
    for (bool correlated : {false, true}) {
        const std::vector<std::array<float, 256>> tiles = noiseTiles(512, correlated, correlated ? 2 : 1);
        const Dft16Result r = runDft16(tiles);
        const std::array<double, 8> m1 = m1NoiseShape(tiles);
        std::array<double, 8> merged = binnedPower(powerOf(r.mergeSpectrum, tiles.size()));
        const double sigma2 = meanRemovedVariance(tiles);
        for (double& s : merged) s /= sumW2Squared() * sigma2;
        for (int j = 0; j < 8; ++j)
            EXPECT_NEAR(merged[size_t(j)], m1[size_t(j)], 1e-4 * m1[size_t(j)]) << (correlated ? "correlated" : "white") << " bin " << j;
        if (correlated) {
            EXPECT_GT(m1[0], m1[7]);
            continue;
        }
        // White noise: tile-mean removal leaves E|N(k)|^2 = sigma^2 (36 - |W(k)|^2 / 256) (W the window's DFT), so
        // bin 0 is (20 + 4 * 32) / 5 / 36 * 256 / 255 = 0.8255, the value Python's noise_shape gives as well.
        EXPECT_NEAR(m1[0], 0.8255, 0.04);
        for (int j = 1; j < 8; ++j) EXPECT_NEAR(m1[size_t(j)], 1.0, 0.05) << "bin " << j;
        // Without the mean removal bin 0 would be near 1: the comparison above can tell the two apart.
        std::vector<std::array<float, 256>> windowed = tiles;
        for (auto& t : windowed)
            for (int v = 0; v < 16; ++v)
                for (int u = 0; u < 16; ++u) t[size_t(v) * 16 + u] = float(t[size_t(v) * 16 + u] * window(u) * window(v));
        const std::array<double, 8> raw = binnedPower(powerOf(runDft16(windowed).spectrum, tiles.size()));
        EXPECT_GT(raw[0] / (sumW2Squared() * sigma2) - merged[0], 0.1);
    }
}

TEST(Merge, Deterministic) {
    SyntheticSpec spec;
    spec.frames = 6;
    spec.textured = true;
    spec.shiftsRaw = {{0, 0}, {2, 0}, {0, 2}, {-2, 4}, {4, -2}, {6, 6}};
    const SyntheticBurst b = makeSyntheticBurst(spec);
    std::vector<std::array<int, 2>> grey;
    for (const auto& s : spec.shiftsRaw) grey.push_back({s[0] / 2, s[1] / 2});
    const std::vector<AlignmentField> f = uniformFields(b.input, grey);
    const std::vector<float> a = merge(b.input, f, 0, noiseModel(0.5, 4), MergeParams{});
    const std::vector<float> c = merge(b.input, f, 0, noiseModel(0.5, 4), MergeParams{});
    ASSERT_EQ(a.size(), c.size());
    EXPECT_EQ(std::memcmp(a.data(), c.data(), a.size() * sizeof(float)), 0);
}

TEST(Merge, RejectsBadInput) {
    SyntheticSpec spec;
    spec.frames = 3;
    const SyntheticBurst b = makeSyntheticBurst(spec);
    MemoryBudget budget(kBudget);
    std::optional<Image<float>> out = Image<float>::allocate(budget, spec.width, spec.height);
    ASSERT_TRUE(out.has_value());
    const PlaneNoise noise = noiseModel(0.5, 4);
    const std::vector<AlignmentField> f = zeroFields(b.input);
    EXPECT_EQ(mergeFrames(b.input, f, 3, noise, MergeParams{}, ones(b.input), &*out).code, StatusCode::kInvalidInput);
    EXPECT_EQ(mergeFrames(b.input, {f[0], f[1]}, 0, noise, MergeParams{}, ones(b.input), &*out).code, StatusCode::kInvalidInput);
    EXPECT_EQ(mergeFrames(b.input, f, 0, noise, params(-1, 0), ones(b.input), &*out).code, StatusCode::kInvalidInput);
    EXPECT_EQ(mergeFrames(b.input, f, 0, noise, params(8, std::nan("")), ones(b.input), &*out).code, StatusCode::kInvalidInput);
    EXPECT_EQ(mergeFrames(b.input, f, 0, noise, MergeParams{}, ones(b.input), nullptr).code, StatusCode::kInvalidInput);
    std::optional<Image<float>> small = Image<float>::allocate(budget, 8, 8);
    EXPECT_EQ(mergeFrames(b.input, f, 0, noise, MergeParams{}, ones(b.input), &*small).code, StatusCode::kInvalidInput);
    std::vector<AlignmentField> bad = f;
    bad[1].offsets.pop_back();
    EXPECT_EQ(mergeFrames(b.input, bad, 0, noise, MergeParams{}, ones(b.input), &*out).code, StatusCode::kInvalidInput);
}
