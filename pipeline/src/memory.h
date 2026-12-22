// Memory budget, budget-tracked images and the peak estimate (spec section 8).
#pragma once

#include <HalideBuffer.h>

#include <atomic>
#include <cstddef>
#include <optional>
#include <utility>
#include <vector>

#include "edgecam/pipeline.h"

namespace edgecam {

// Counts tracked bytes against a limit. Thread safe (lock-free): reserve never lets
// current() exceed limit(), and peak() is the maximum current() ever reached.
class MemoryBudget {
public:
    explicit MemoryBudget(size_t limitBytes) : limit_(limitBytes) {}
    MemoryBudget(const MemoryBudget&) = delete;
    MemoryBudget& operator=(const MemoryBudget&) = delete;

    // False, with nothing reserved, if current + bytes > limit.
    bool reserve(size_t bytes);
    // Counts bytes without checking the limit (adopted buffers); updates the peak.
    void force(size_t bytes);
    void release(size_t bytes);
    size_t current() const { return current_.load(); }
    size_t peak() const { return peak_.load(); }
    size_t limit() const { return limit_; }

private:
    void raisePeak(size_t value);
    const size_t limit_;
    std::atomic<size_t> current_{0};
    std::atomic<size_t> peak_{0};
};

// Move-only planar image (x, y, c with c outermost) whose bytes are counted in a MemoryBudget
// for its lifetime.
template <class T>
class Image {
public:
    Image() = default;
    Image(const Image&) = delete;
    Image& operator=(const Image&) = delete;
    Image(Image&& o) noexcept { moveFrom(o); }
    Image& operator=(Image&& o) noexcept {
        if (this != &o) {
            reset();
            moveFrom(o);
        }
        return *this;
    }
    ~Image() { reset(); }

    // nullopt if the bytes do not fit the budget (nothing reserved) or the size is invalid.
    static std::optional<Image<T>> allocate(MemoryBudget& budget, int width, int height, int channels = 1) {
        if (width <= 0 || height <= 0 || channels <= 0) return std::nullopt;
        const size_t count = size_t(width) * size_t(height) * size_t(channels);
        if (count > budget.limit() / sizeof(T)) return std::nullopt;
        const size_t bytes = count * sizeof(T);
        if (!budget.reserve(bytes)) return std::nullopt;
        Image<T> img;
        img.budget_ = &budget;
        img.bytes_ = bytes;
        img.w_ = width;
        img.h_ = height;
        img.c_ = channels;
        img.data_.assign(count, T());
        return img;
    }

    // Counts the adopted bytes; may exceed the limit (the caller checked the estimate).
    static Image<T> adopt(MemoryBudget& budget, std::vector<T>&& data, int width, int height, int channels) {
        Image<T> img;
        img.budget_ = &budget;
        img.bytes_ = data.size() * sizeof(T);
        img.w_ = width;
        img.h_ = height;
        img.c_ = channels;
        img.data_ = std::move(data);
        budget.force(img.bytes_);
        return img;
    }

    T* data() { return data_.data(); }
    const T* data() const { return data_.data(); }
    int width() const { return w_; }
    int height() const { return h_; }
    int channels() const { return c_; }

    // Non-owning view, dims (x, y) or (x, y, c).
    Halide::Runtime::Buffer<T> buffer() {
        if (c_ == 1) return Halide::Runtime::Buffer<T>(data_.data(), w_, h_);
        return Halide::Runtime::Buffer<T>(data_.data(), w_, h_, c_);
    }

    // Frees now and releases the counted bytes. Safe to call repeatedly.
    void reset() {
        if (budget_) budget_->release(bytes_);
        budget_ = nullptr;
        bytes_ = 0;
        w_ = h_ = c_ = 0;
        std::vector<T>().swap(data_);
    }

private:
    void moveFrom(Image& o) {
        budget_ = o.budget_;
        bytes_ = o.bytes_;
        w_ = o.w_;
        h_ = o.h_;
        c_ = o.c_;
        data_ = std::move(o.data_);
        o.budget_ = nullptr;
        o.bytes_ = 0;
        o.w_ = o.h_ = o.c_ = 0;
        o.data_.clear();
    }

    MemoryBudget* budget_ = nullptr;
    size_t bytes_ = 0;
    int w_ = 0, h_ = 0, c_ = 0;
    std::vector<T> data_;
};

// Spec section 8. P = width * height; tile grid (w/16 + 1) x (h/16 + 1) (257 x 193 at 4096x3072).
// Stage A (align and merge): 2NP frames, two grey pyramids of uint16 (2 x 2 (P/4)(1 + 1/4 + 1/64 + 1/1024)),
// N offset/distance records of 8 bytes per tile, merged Bayer 4P.
size_t estimateStageABytes(int width, int height, int frames);
// Stage B (finish): merged 4P, linear RGB 12P, an additional 12P for Night adjustment when enabled, Y 4P, two exposures and two weights 16P x 4/3,
// 8-bit output 3 x (W - 16) x (H - 16), plus 2P of linear output when params.produceLinear, plus the gain map
// ceil((W - 16) / d) x ceil((H - 16) / d) bytes when params.gainMap.enabled (M3 spec 6.4; d = gainMap.downscale).
size_t estimateStageBBytes(int width, int height, const ModeParams& params);
// Stage C (M3 spec 6.4, bracket fusion; 0 is never returned, the caller decides whether it applies). What runPipeline
// tracks while bracketMerge runs, with F = (W/16 + 1)(H/16 + 1) x 8 the one offset field, R = pyramidBytes(W, H),
// H2 = pyramidBuildExtraBytes(W, H), T = alignTransientBytes(W/2, H/2):
//   throughout:       merged 4P + long frame 2P + F
//   alignment pass:   + reference pyramid R + max(normalised long 2P + long pyramid while built R + H2, long pyramid R + T)
//                     (passes run one at a time and free their buffers in between, so one pass is the peak of all 4)
//   ratio measure:    + R + the ratio samples 8 x 4 x ceil(W/4) x ceil(H/4)
//   fusion:           + fused 4P + per-row weight statistics 3 x (H/2) x 4 (both pyramids released after alignment)
// The maximum of the three phases; at 4096x3072 fusion: 10P + F + S = 126,244,360 bytes.
size_t estimateStageCBytes(int width, int height);
// Stage R (M4 spec 6.8, sharpness; the caller decides whether it applies): the frames 2 N P, and the grey and band
// images of measureSharpness, W/2 x H/2 floats each (P bytes each): 2 N P + 2 P (402,653,184 at 4096x3072, N = 15).
size_t estimateStageRBytes(int width, int height, int frames);
// Tracked bytes of buildPyramid's four levels for a width x height Bayer frame (sizes rounded up as buildPyramid does).
size_t pyramidBytes(int width, int height);
// Bound on what buildPyramid holds beyond its four levels while it runs: the /2 intermediate inside L2.
size_t pyramidBuildExtraBytes(int width, int height);
// Bound on what alignFrame and residualStats allocate for one alternate frame beyond the output field (read from
// align.cpp): per level at most the coarser field, three candidate fields (8 bytes per tile each), three uint64 distance
// sums, the scored, start and result fields and one more sum array: under 96 bytes per tile of that level (at L0 the
// zero-bias check adds a zero field and two sum arrays, 24 bytes, after the candidates are gone); plus the residual
// ratios (8 bytes per L0 tile). greyWidth x greyHeight is pyramid level 0.
size_t alignTransientBytes(int greyWidth, int greyHeight);
// Bytes of measureExposureRatio's sample buffer (reserved once at its maximum): 8 x 4 x ceil(W/4) x ceil(H/4).
size_t ratioSampleBytes(int width, int height);
// Largest frame count whose estimatePeakBytes fits params.memoryBudgetBytes (0 if none; capped at 1024).
int maxFramesWithinBudget(int width, int height, const ModeParams& params);
// The same with longFrames long frames besides the base frames counted (M3): the largest base frame count that fits.
int maxFramesWithinBudget(int width, int height, int longFrames, const ModeParams& params);

}  // namespace edgecam
