// Bracket fusion driver (M3 spec 6.3 step 6). See bracket.h and generators/bracket_generator.cpp.
#include "bracket.h"

#include <HalideBuffer.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <utility>

#include "hl_bracket_fuse.h"

namespace edgecam {

namespace {

using Clock = std::chrono::steady_clock;

double msSince(Clock::time_point t0) { return std::chrono::duration<double, std::milli>(Clock::now() - t0).count(); }

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, "bracket: " + message}; }

Status overBudget(const std::string& what, size_t bytes, const MemoryBudget& budget) {
    return {StatusCode::kBudgetExceeded, "bracket: " + what + " (" + std::to_string(bytes) +
                                             " bytes) does not fit the memory budget (" + std::to_string(budget.current()) +
                                             " of " + std::to_string(budget.limit()) + " bytes in use)"};
}

// Bytes counted in the budget for containers that are not Image<T> (the alignment field).
class Reservation {
public:
    explicit Reservation(MemoryBudget& budget) : budget_(budget) {}
    Reservation(const Reservation&) = delete;
    Reservation& operator=(const Reservation&) = delete;
    ~Reservation() { budget_.release(bytes_); }
    bool add(size_t bytes) {
        if (!budget_.reserve(bytes)) return false;
        bytes_ += bytes;
        return true;
    }

private:
    MemoryBudget& budget_;
    size_t bytes_ = 0;
};

double meanBlack(const FrameMetadata& m) {
    double b = 0;
    for (float v : m.blackLevel) b += double(v) / 4;
    return b;
}

std::string formatG(double v) {
    char buf[32];
    std::snprintf(buf, sizeof buf, "%g", v);
    return buf;
}

bool positiveFinite(double v) { return std::isfinite(v) && v > 0; }

// The long frame's quad for merged quad (u, v): the offset of L0 tile (round(u / 8), round(v / 8)) clamped to the grid,
// the displaced quad clamped to the image (as hl_bracket_fuse).
void longQuad(const AlignmentField& f, int u, int v, int qw, int qh, int* lu, int* lv) {
    const int ti = std::clamp((u + 4) / 8, 0, f.tilesX - 1), tj = std::clamp((v + 4) / 8, 0, f.tilesY - 1);
    const size_t t = size_t(tj) * f.tilesX + ti, plane = size_t(f.tilesX) * f.tilesY;
    *lu = std::clamp(u + int(f.offsets[t]), 0, qw - 1);
    *lv = std::clamp(v + int(f.offsets[plane + t]), 0, qh - 1);
}

Halide::Runtime::Buffer<float> noiseBuffer(const PlaneNoise& n) {
    Halide::Runtime::Buffer<float> b(8);
    for (int p = 0; p < 4; ++p) {
        b(p) = float(n.a[size_t(p)]);
        b(4 + p) = float(n.b[size_t(p)] + n.dark[size_t(p)]);
    }
    return b;
}

}  // namespace

Status normaliseLong(const uint16_t* longFrame, int width, int height, const FrameMetadata& longMeta,
                     const FrameMetadata& refMeta, double ratio, MemoryBudget& budget, Image<uint16_t>* out) {
    if (longFrame == nullptr || out == nullptr) return invalid("normaliseLong: null frame or output");
    if (width < 2 || height < 2) return invalid("normaliseLong: size below 2x2");
    if (!positiveFinite(ratio)) return invalid("normaliseLong: ratio " + formatG(ratio) + " is not positive");
    std::optional<Image<uint16_t>> img = Image<uint16_t>::allocate(budget, width, height, 1);
    if (!img) {
        out->reset();
        return overBudget("normalised long frame", size_t(width) * height * sizeof(uint16_t), budget);
    }
    uint16_t* dst = img->data();
    const double inv = 1.0 / ratio;
    for (int y = 0; y < height; ++y)
        for (int x = 0; x < width; ++x) {
            const size_t p = size_t(2 * (y & 1) + (x & 1)), i = size_t(y) * width + x;
            const double v = (double(longFrame[i]) - longMeta.blackLevel[p]) * inv + refMeta.blackLevel[p];
            dst[i] = uint16_t(std::clamp(std::round(v), 0.0, 65535.0));
        }
    *out = std::move(*img);
    return {};
}

std::optional<double> measureExposureRatio(const Image<float>& merged, const uint16_t* longFrame, const AlignmentField& field,
                                           const FrameMetadata& longMeta, const FrameMetadata& refMeta, size_t* samples) {
    if (samples) *samples = 0;
    const int w = merged.width(), h = merged.height();
    if (longFrame == nullptr || w < 2 || h < 2 || field.tilesX <= 0 || field.tilesY <= 0 ||
        field.offsets.size() != size_t(field.tilesX) * field.tilesY * 2)
        return std::nullopt;
    const int qw = w / 2, qh = h / 2;
    double mMin[4], lMax[4];
    for (int p = 0; p < 4; ++p) {
        mMin[p] = 0.02 * (double(refMeta.whiteLevel) - refMeta.blackLevel[size_t(p)]);
        lMax[p] = 0.8 * (double(longMeta.whiteLevel) - longMeta.blackLevel[size_t(p)]);
    }
    std::vector<double> ratios;
    ratios.reserve(ratioSampleBytes(w, h) / sizeof(double));   // the most samples there can be; counted by the caller
    const float* m = merged.data();
    for (int v = 0; v < qh; v += 2)
        for (int u = 0; u < qw; u += 2) {
            int lu = 0, lv = 0;
            longQuad(field, u, v, qw, qh, &lu, &lv);
            for (int dy = 0; dy < 2; ++dy)
                for (int dx = 0; dx < 2; ++dx) {
                    const int p = 2 * dy + dx;
                    const double mv = m[size_t(2 * v + dy) * w + 2 * u + dx];
                    const double lv0 = double(longFrame[size_t(2 * lv + dy) * w + 2 * lu + dx]) - longMeta.blackLevel[size_t(p)];
                    if (mv >= mMin[p] && lv0 <= lMax[p]) ratios.push_back(lv0 / mv);
                }
        }
    if (samples) *samples = ratios.size();
    if (ratios.size() < 1000) return std::nullopt;
    const size_t mid = ratios.size() / 2;
    std::nth_element(ratios.begin(), ratios.begin() + std::ptrdiff_t(mid), ratios.end());
    double median = ratios[mid];
    if (ratios.size() % 2 == 0) median = 0.5 * (median + *std::max_element(ratios.begin(), ratios.begin() + std::ptrdiff_t(mid)));
    if (!positiveFinite(median)) return std::nullopt;
    return median;
}

Status bracketMerge(const BracketInputs& in, const BracketParams& params, const AlignParams& align, MemoryBudget& budget,
                    BracketStats* stats) {
    if (stats == nullptr) return invalid("null stats");
    if (in.merged == nullptr || in.longFrame == nullptr || in.longMeta == nullptr || in.refMeta == nullptr ||
        in.refPyramid == nullptr || in.baseNoise == nullptr || in.longNoise == nullptr)
        return invalid("missing input");
    const int w = in.width, h = in.height;
    if (w < 2 || h < 2 || w % 2 != 0 || h % 2 != 0) return invalid("size " + std::to_string(w) + "x" + std::to_string(h) + " is not even");
    if (in.merged->width() != w || in.merged->height() != h || in.merged->channels() != 1)
        return invalid("merged image is not " + std::to_string(w) + "x" + std::to_string(h));
    if (in.baseFrames < 1) return invalid("baseFrames " + std::to_string(in.baseFrames) + " is below 1");
    if (!(params.motionSigma > 0) || !std::isfinite(params.motionSigma)) return invalid("motionSigma is not positive");
    if (!(params.clipFraction > 0) || !(params.clipFraction <= 1)) return invalid("clipFraction is outside (0, 1]");
    const FrameMetadata& lm = *in.longMeta;
    const FrameMetadata& rm = *in.refMeta;
    const double nominal = (double(lm.exposureNs) * lm.iso) / (double(rm.exposureNs) * rm.iso);
    if (!positiveFinite(nominal)) return invalid("nominal exposure ratio " + formatG(nominal) + " is not positive");
    for (int p = 0; p < 4; ++p)
        if (!(double(lm.whiteLevel) > lm.blackLevel[size_t(p)]) || !(double(rm.whiteLevel) > rm.blackLevel[size_t(p)]))
            return invalid("white level is not above the black level");

    BracketStats st;
    st.nominalRatio = nominal;

    // Normalise with ratio r, align against the reference into field, release l' and its pyramid. alignFrame gets the
    // base frame's noise (bracket.h). Adds to alignMs.
    Reservation fieldBytes(budget);
    AlignmentField field;
    const size_t tiles = size_t(w / 16 + 1) * size_t(h / 16 + 1);
    if (!fieldBytes.add(tiles * 8)) return overBudget("alignment field", tiles * 8, budget);
    const size_t transientBytes = alignTransientBytes(w / 2, h / 2), sampleBytes = ratioSampleBytes(w, h);
    // One measurement, its sample buffer counted while it runs.
    auto measure = [&](size_t* samples, std::optional<double>* ratio) -> Status {
        Reservation sampleRes(budget);
        if (!sampleRes.add(sampleBytes)) return overBudget("ratio samples", sampleBytes, budget);
        *ratio = measureExposureRatio(*in.merged, in.longFrame, field, lm, rm, samples);
        return {};
    };
    auto alignWith = [&](double r) -> Status {
        const Clock::time_point t0 = Clock::now();
        field = AlignmentField{};
        Image<uint16_t> norm;
        if (Status s = normaliseLong(in.longFrame, w, h, lm, rm, r, budget, &norm); !s.ok()) return s;
        Pyramid longPyr;
        if (Status s = buildPyramid(norm.data(), w, h, budget, &longPyr); !s.ok()) return s;
        norm.reset();
        Reservation transient(budget);   // alignFrame's own temporaries, freed with this pass
        if (!transient.add(transientBytes)) return overBudget("alignment temporaries", transientBytes, budget);
        if (Status s = alignFrame(*in.refPyramid, longPyr, align, *in.baseNoise, meanBlack(rm), &field); !s.ok()) return s;
        std::vector<float>().swap(field.distance);
        st.alignMs += msSince(t0);
        return {};
    };

    // Spec 6.3 steps 6.1 to 6.3 with the M3 Task 2 amendment: nominal normalise, align, measure (spec D3). A l' that is
    // uniformly darker or brighter than the reference makes the aligner move tiles along the local gradient, which pulls
    // the measured median towards the normalisation ratio (3.4 actual against 4 nominal reads 3.60 on the smooth
    // synthetic scene, inside a 10% tolerance). So while the measurement differs from the ratio l' was normalised with by
    // more than kRealignTolerance, normalise again with the measurement, align again and measure again (at most
    // kMaxRealigns times).
    //
    // Seed (M3 Task 3 review m1): a l' much brighter than the reference (actual / nominal above about 1.35) aligns
    // wrongly, the l <= 0.8 white cut then keeps darker long-frame positions and the median reads low; each re-alignment
    // moves only a few percent, so the loop stops short. So before the first alignment the ratio is measured once with a
    // zero offset field (no motion assumed; the field's bytes and the samples are already counted), and when that
    // differs from nominal by more than params.ratioTolerance, it is the first normalisation ratio instead of nominal.
    constexpr double kRealignTolerance = 0.02;
    constexpr int kMaxRealigns = 3;
    double normRatio = nominal;
    double measureMs = 0;
    Clock::time_point t = Clock::now();
    {
        field = zeroField(w / 2, h / 2);
        size_t seedSamples = 0;
        std::optional<double> seed;
        if (Status s = measure(&seedSamples, &seed); !s.ok()) return s;
        if (seed && std::fabs(*seed / nominal - 1) > params.ratioTolerance) {
            normRatio = *seed;
            st.seeded = true;
        }
    }
    measureMs += msSince(t);
    if (Status s = alignWith(normRatio); !s.ok()) return s;
    st.alignPasses = 1;
    t = Clock::now();
    if (Status s = measure(&st.ratioSamples, &st.measuredRatio); !s.ok()) return s;
    measureMs += msSince(t);
    while (st.measuredRatio && std::fabs(*st.measuredRatio / normRatio - 1) > kRealignTolerance &&
           st.alignPasses <= kMaxRealigns) {
        normRatio = *st.measuredRatio;
        if (Status s = alignWith(normRatio); !s.ok()) return s;
        ++st.alignPasses;
        st.realigned = true;
        t = Clock::now();
        size_t samples = 0;
        // Too few samples after a re-alignment (not expected: about the same pixels qualify) keeps the last measurement.
        std::optional<double> again;
        if (Status s = measure(&samples, &again); !s.ok()) return s;
        measureMs += msSince(t);
        if (!again) break;
        st.measuredRatio = again;
        st.ratioSamples = samples;
    }
    // Both pyramids are done with: the long one went with its pass, the reference goes now (before the fused image).
    for (auto& level : in.refPyramid->levels) level.reset();
    st.converged = !st.measuredRatio || std::fabs(*st.measuredRatio / normRatio - 1) <= kRealignTolerance;
    if (!st.converged)
        st.warnings.push_back("exposure ratio did not converge: measured " + formatG(*st.measuredRatio) + " after " +
                              std::to_string(st.alignPasses) + " alignment passes, aligned with " + formatG(normRatio));
    if (st.measuredRatio && std::fabs(*st.measuredRatio / nominal - 1) > params.ratioTolerance)
        st.warnings.push_back("exposure ratio measured " + formatG(*st.measuredRatio) + ", nominal " + formatG(nominal));
    if (st.measuredRatio) {
        st.ratioUsed = *st.measuredRatio;
        st.ratioSource = "measured";
    } else {
        st.ratioUsed = nominal;
        st.ratioSource = "nominal";
        st.warnings.push_back("too few pixels to measure the exposure ratio");
    }

    t = Clock::now();
    // Fuse.
    const int qw = w / 2, qh = h / 2;
    std::optional<Image<float>> fusedOpt = Image<float>::allocate(budget, w, h, 1);
    if (!fusedOpt) return overBudget("fused image", size_t(w) * h * sizeof(float), budget);
    Image<float> fused = std::move(*fusedOpt);
    std::optional<Image<int32_t>> rowStatsOpt = Image<int32_t>::allocate(budget, 3, qh, 1);
    if (!rowStatsOpt) return overBudget("weight statistics", size_t(3) * qh * sizeof(int32_t), budget);
    Image<int32_t> rowStats = std::move(*rowStatsOpt);

    Halide::Runtime::Buffer<float> mergedBuf = in.merged->buffer();
    Halide::Runtime::Buffer<uint16_t> longBuf(const_cast<uint16_t*>(in.longFrame), w, h);
    Halide::Runtime::Buffer<int16_t> offsetsBuf(field.offsets.data(), field.tilesX, field.tilesY, 2);
    Halide::Runtime::Buffer<float> blackBuf(4);
    for (int p = 0; p < 4; ++p) blackBuf(p) = lm.blackLevel[size_t(p)];
    Halide::Runtime::Buffer<float> baseNoiseBuf = noiseBuffer(*in.baseNoise), longNoiseBuf = noiseBuffer(*in.longNoise);
    Halide::Runtime::Buffer<float> fusedBuf = fused.buffer();
    Halide::Runtime::Buffer<int32_t> statsBuf = rowStats.buffer();
    const float clipLevel = float(params.clipFraction * lm.whiteLevel);
    const int err = hl_bracket_fuse(mergedBuf, longBuf, offsetsBuf, blackBuf, baseNoiseBuf, longNoiseBuf, float(st.ratioUsed),
                                    in.baseFrames, clipLevel, float(params.motionSigma), fusedBuf, statsBuf);
    if (err != 0) return {StatusCode::kInternal, "bracket: hl_bracket_fuse failed (" + std::to_string(err) + ")"};

    long long heavy = 0, clipped = 0, rejected = 0;
    for (int v = 0; v < qh; ++v) {
        const int32_t* row = rowStats.data() + size_t(v) * 3;
        heavy += row[0];
        clipped += row[1];
        rejected += row[2];
    }
    const double quads = double(qw) * qh;
    st.longWeightFraction = double(heavy) / (double(w) * h);
    st.clippedFraction = double(clipped) / quads;
    st.motionRejectedFraction = quads > double(clipped) ? double(rejected) / (quads - double(clipped)) : 0.0;
    *in.merged = std::move(fused);
    st.fuseMs = measureMs + msSince(t);
    *stats = std::move(st);
    return {};
}

}  // namespace edgecam
