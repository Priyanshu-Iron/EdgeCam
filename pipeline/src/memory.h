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
// Stage B (finish): merged 4P, linear RGB 12P, Y 4P, two exposures and two weights 16P x 4/3,
// 8-bit output 3 x (W - 16) x (H - 16), plus 2P of linear output when params.produceLinear.
size_t estimateStageBBytes(int width, int height, const ModeParams& params);
// Largest frame count whose estimatePeakBytes fits params.memoryBudgetBytes (0 if none; capped at 1024).
int maxFramesWithinBudget(int width, int height, const ModeParams& params);

}  // namespace edgecam
