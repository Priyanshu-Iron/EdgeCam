// runPipeline (spec sections 6.1 to 6.8 and 8): checks, hot pixels, reference, per-alternate pyramid and alignment,
// merge, linear output, linear finish, tone and output, report.
//
// Memory accounting. Every buffer the pipeline holds is counted in one MemoryBudget, so trackedPeakBytes is honest:
// the frames (2NP), pyramids (and their /2 intermediates, inside buildPyramid), the alignment records (8 bytes per L0
// tile and frame, reduced to the 4 bytes of offsets once a frame's residual statistics are taken), a bound on
// alignFrame's and residualStats' own temporaries (alignTransientBytes), the merge's copy of the offsets and blacks,
// the merged Bayer image, the linear output and every finish buffer. They stay within estimatePeakBytes by ordering,
// without changing the estimate: during alignment the merged image (4P) is not yet allocated, which leaves room for
// the third cached reference-candidate pyramid (0.67P) and the alignment temporaries (about 0.5P); during the merge
// the pyramids (1.34P) are gone and the offsets copy takes the 4 bytes per tile and frame that the dropped distances
// freed. Halide-internal temporaries remain untracked, as spec section 8 says.

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <exception>
#include <new>
#include <optional>
#include <string>
#include <utility>
#include <vector>

#include "align.h"
#include "colour.h"
#include "edgecam/params.h"
#include "edgecam/pipeline.h"
#include "finish.h"
#include "hot_pixels.h"
#include "memory.h"
#include "merge.h"
#include "noise_model.h"
#include "pipeline_detail.h"
#include "reference.h"
#include "report.h"

namespace edgecam {

namespace {

using Clock = std::chrono::steady_clock;

double msSince(Clock::time_point t0) { return std::chrono::duration<double, std::milli>(Clock::now() - t0).count(); }

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, message}; }

Status overBudget(const std::string& what, size_t bytes, const MemoryBudget& budget) {
    return {StatusCode::kBudgetExceeded, what + " (" + std::to_string(bytes) + " bytes) does not fit the memory budget (" +
                                             std::to_string(budget.current()) + " of " + std::to_string(budget.limit()) +
                                             " bytes in use)"};
}

// Bytes counted in the budget for containers that are not Image<T> (frames, alignment records, temporaries).
class Tracked {
public:
    explicit Tracked(MemoryBudget& budget) : budget_(budget) {}
    Tracked(const Tracked&) = delete;
    Tracked& operator=(const Tracked&) = delete;
    ~Tracked() { releaseAll(); }
    bool add(size_t bytes) {
        if (!budget_.reserve(bytes)) return false;
        bytes_ += bytes;
        return true;
    }
    void release(size_t bytes) {
        bytes = std::min(bytes, bytes_);
        budget_.release(bytes);
        bytes_ -= bytes;
    }
    void releaseAll() { release(bytes_); }

private:
    MemoryBudget& budget_;
    size_t bytes_ = 0;
};

int ceilDiv(int a, int b) { return (a + b - 1) / b; }

// Upper bound on what alignFrame and residualStats allocate for one alternate frame beyond the output field (read from
// align.cpp): per level at most the coarser field, three candidate fields (8 bytes per tile each), three uint64 distance
// sums, the scored, start and result fields and one more sum array: under 96 bytes per tile of that level (at L0 the
// zero-bias check adds a zero field and two sum arrays, 24 bytes, after the candidates are gone); plus the residual
// ratios (8 bytes per L0 tile).
size_t alignTransientBytes(int greyWidth, int greyHeight) {
    const size_t tiles0 = size_t(greyWidth / 8 + 1) * size_t(greyHeight / 8 + 1);
    size_t tiles = tiles0;
    int w = greyWidth, h = greyHeight;
    for (int level = 1; level < 4; ++level) {
        const int steps = level == 1 ? 1 : 2;   // L1 = L0 / 2, L2 = L1 / 4, L3 = L2 / 4
        for (int s = 0; s < steps; ++s) {
            w = ceilDiv(w, 2);
            h = ceilDiv(h, 2);
        }
        tiles += size_t(ceilDiv(w, 8)) * size_t(ceilDiv(h, 8));
    }
    return 96 * tiles + 8 * tiles0;
}

double meanBlack(const FrameMetadata& m) {
    double b = 0;
    for (float v : m.blackLevel) b += double(v) / 4;
    return b;
}

bool within1Percent(double v, double first) { return std::fabs(v - first) <= 0.01 * std::fabs(first); }

// One-frame "merge" (spec 6.1 step 3): the frame itself, minus its black per CFA position.
void frameAboveBlack(const uint16_t* frame, const FrameMetadata& m, int w, int h, Image<float>* out) {
    float* dst = out->data();
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            const size_t i = size_t(y) * w + x;
            dst[i] = float(frame[i]) - m.blackLevel[size_t(2 * (y & 1) + (x & 1))];
        }
}

// The burst.json "frames" index of frame n (execute stamps every frame's position at entry when it has none).
int manifestIndexOf(const BurstInput& burst, int n) { return burst.frames[size_t(n)].manifestIndex; }

// |a - b| without overflow.
uint64_t absDiff(int64_t a, int64_t b) { return a > b ? uint64_t(a) - uint64_t(b) : uint64_t(b) - uint64_t(a); }

// The count entries of candidates (positions) nearest the shutter, ties to the earlier position, in ascending order.
std::vector<int> nearestToShutter(const BurstInput& burst, std::vector<int> candidates, size_t count) {
    const int64_t shutter = burst.shutterTimestampNs;
    std::stable_sort(candidates.begin(), candidates.end(), [&](int a, int b) {
        const uint64_t da = absDiff(burst.frames[size_t(a)].timestampNs, shutter);
        const uint64_t db = absDiff(burst.frames[size_t(b)].timestampNs, shutter);
        return da != db ? da < db : a < b;
    });
    if (candidates.size() > count) candidates.resize(count);
    std::sort(candidates.begin(), candidates.end());
    return candidates;
}

std::string formatG(double v) {
    char buf[32];
    std::snprintf(buf, sizeof buf, "%g", v);
    return buf;
}

// Which frames runPipeline uses (M3 spec 6.3 steps 1, 2 and 4), decided by the checks before anything is allocated.
struct Selection {
    std::vector<int> base;        // positions in burst.frames of the base frames used, ascending
    int longPos = -1;             // position of the long frame, -1 if none
    std::vector<int> candidates;  // reference candidates: indices into base (so, after selection, into the kept frames)
};

struct Run {
    BurstInput& burst;
    const Calibration* cal;
    const ModeParams& params;
    MemoryBudget& budget;
    ReportData& rep;
    PipelineOutput& out;

    Status checks(Selection* sel);
    Status execute();
};

// Spec 6.1 step 2 (M2) and M3 6.3 step 1, in their order; nothing is allocated before these pass.
Status Run::checks(Selection* sel) {
    const int available = int(burst.frames.size());
    if (available < 1) return invalid("no complete frames");
    if (params.maxFrames < 1) return invalid("maxFrames " + std::to_string(params.maxFrames) + " must be at least 1");
    const int w = burst.width, h = burst.height;
    if (w < 16 || h < 16 || w % 2 != 0 || h % 2 != 0)
        return invalid("frame size " + std::to_string(w) + "x" + std::to_string(h) + " must be even and at least 16x16");
    const size_t frameSize = size_t(w) * size_t(h);
    if (burst.pixels.size() != frameSize * size_t(available))
        return invalid("pixel count " + std::to_string(burst.pixels.size()) + " is not " + std::to_string(available) +
                       " frames of " + std::to_string(w) + "x" + std::to_string(h));

    // Roles: base frames are merged; at most one long frame.
    std::vector<int> bases, longs;
    for (int n = 0; n < available; ++n) (burst.frames[size_t(n)].role == FrameRole::kLong ? longs : bases).push_back(n);
    rep.framesAvailable = std::max(burst.framesAvailable, int(bases.size()));
    if (longs.size() > 1)
        return invalid("at most one long frame (frames " + std::to_string(manifestIndexOf(burst, longs[0])) + " and " +
                       std::to_string(manifestIndexOf(burst, longs[1])) + " are long)");
    if (bases.empty()) return invalid("no base frames (only a long frame)");
    sel->longPos = longs.empty() ? -1 : longs.front();

    // Base selection: the first maxFrames, or with a shutter time those nearest it.
    const bool byShutter = burst.shutterTimestampNs != 0;
    const size_t usedCount = std::min(size_t(params.maxFrames), bases.size());
    if (byShutter) {
        sel->base = nearestToShutter(burst, bases, usedCount);
    } else {
        sel->base.assign(bases.begin(), bases.begin() + std::ptrdiff_t(usedCount));
    }
    const int used = int(sel->base.size());
    for (int n : sel->base) rep.framesUsed.push_back(manifestIndexOf(burst, n));

    const FrameMetadata& first = burst.frames[size_t(sel->base.front())];
    rep.iso = first.iso;
    rep.exposureNs = first.exposureNs;
    for (int k = 1; k < used; ++k) {
        const FrameMetadata& m = burst.frames[size_t(sel->base[size_t(k)])];
        if (!within1Percent(double(m.exposureNs), double(first.exposureNs)) || !within1Percent(double(m.iso), double(first.iso)))
            return invalid("base frames have mixed exposures (frame " + std::to_string(m.manifestIndex) + ": " +
                           std::to_string(m.exposureNs) + " ns at ISO " + std::to_string(m.iso) + ", frame " +
                           std::to_string(first.manifestIndex) + ": " + std::to_string(first.exposureNs) + " ns at ISO " +
                           std::to_string(first.iso) + ")");
    }

    const double strength = params.finish.shadingStrength;
    if (!std::isfinite(strength) || strength < 0)
        return invalid("shadingStrength " + std::to_string(strength) + " must be finite and >= 0");
    if (Status s = validateModeParams(params); !s.ok()) return s;

    if (sel->longPos >= 0) {
        const FrameMetadata& l = burst.frames[size_t(sel->longPos)];
        const double ratio = (double(l.exposureNs) * double(l.iso)) / (double(first.exposureNs) * double(first.iso));
        if (!(ratio >= params.bracket.minRatio))   // also refuses NaN
            return invalid("long frame ratio below " + formatG(params.bracket.minRatio) + " (nominal " + formatG(ratio) +
                           ", frame " + std::to_string(l.manifestIndex) + ")");
    }

    // Reference candidates: the first 3 base frames used, or the 3 nearest the shutter.
    std::vector<int> idx(static_cast<size_t>(used));
    for (int k = 0; k < used; ++k) idx[size_t(k)] = k;
    const size_t nCand = std::min<size_t>(3, size_t(used));
    if (byShutter) {
        // nearestToShutter works on burst positions; map back to indices into sel->base.
        const std::vector<int> nearest = nearestToShutter(burst, sel->base, nCand);
        for (int pos : nearest)
            sel->candidates.push_back(int(std::find(sel->base.begin(), sel->base.end(), pos) - sel->base.begin()));
        rep.referenceRule = "nearestShutter3";
    } else {
        sel->candidates.assign(idx.begin(), idx.begin() + std::ptrdiff_t(nCand));
        rep.referenceRule = "first3";
    }

    if (cal != nullptr) {
        rep.calibrated = true;
        rep.calSource = cal->source;
        rep.calCreatedAt = cal->createdAt;
        rep.calSchemaVersion = cal->schemaVersion;
        if (cal->schemaVersion != 1)
            return {StatusCode::kUnsupportedCalibrationSchema,
                    "calibration schema " + std::to_string(cal->schemaVersion) + " is not supported (expected 1)"};
        // Covers cameraId, model, size, CFA and white level; finishLinear relies on it for the CFA.
        std::vector<std::string> identityWarnings;
        Status s = checkCalibrationIdentity(*cal, burst, &identityWarnings);
        if (!s.ok()) return s;
        for (const std::string& wmsg : identityWarnings) {
            rep.calWarnings.push_back(wmsg);
            rep.warnings.push_back(wmsg);
        }
    } else {
        // Deliberately stricter than "the reference frame" (spec 6.1 amendment): the reference is one of the
        // candidates and is not known yet, so each of them must carry the HAL profile.
        for (int k : sel->candidates) {
            const FrameMetadata& m = burst.frames[size_t(sel->base[size_t(k)])];
            if (!m.halNoiseProfile)
                return invalid("no calibration and no HAL noise profile (frame " + std::to_string(m.manifestIndex) + ")");
        }
    }

    const size_t estimate = estimatePeakBytes(w, h, used, params);
    rep.estimatedPeakBytes = estimate;
    if (estimate > params.memoryBudgetBytes) {
        const int fit = std::min({maxFramesWithinBudget(w, h, params), params.maxFrames, available});
        return {StatusCode::kBudgetExceeded,
                "estimated peak " + std::to_string(estimate) + " bytes for " + std::to_string(used) + " frames of " +
                    std::to_string(w) + "x" + std::to_string(h) + " exceeds the memory budget of " +
                    std::to_string(params.memoryBudgetBytes) + " bytes; the budget fits at most " + std::to_string(fit) +
                    " frames"};
    }
    return {};
}

Status Run::execute() {
    rep.folder = burst.sourceFolder;
    rep.cameraId = burst.cameraId;
    rep.model = burst.model;
    rep.framesAvailable = std::max(burst.framesAvailable, int(burst.frames.size()));
    // Report indices are manifest indices; a frame not from a folder is known by its position at entry.
    for (size_t n = 0; n < burst.frames.size(); ++n)
        if (burst.frames[n].manifestIndex < 0) burst.frames[n].manifestIndex = int(n);
    Selection sel;
    if (Status s = checks(&sel); !s.ok()) return s;
    const int used = int(sel.base.size());

    const int w = burst.width, h = burst.height, gw = w / 2, gh = h / 2;
    const size_t frameSize = size_t(w) * size_t(h);
    // Only the frames used take part; the others are freed now, before anything is tracked. The long frame goes into a
    // buffer of its own, so the merge sees base frames only.
    detail::LongFrame longFrame;
    detail::selectFrames(burst, sel.base, sel.longPos, &longFrame);
    if (sel.longPos >= 0) {
        // Bracket fusion is not built yet (M3 Task 3): the long frame is released unused.
        std::vector<uint16_t>().swap(longFrame.pixels);
        rep.warnings.push_back("long frame ignored: bracketing not built");
    }
    Tracked frames(budget);
    if (!frames.add(burst.pixels.size() * sizeof(uint16_t))) return overBudget("frames", burst.pixels.size() * 2, budget);

    // Hot pixels (6.2), in place before anything else. Noise at the burst's ISO and exposure (frame 0; all frames
    // agree within 1 %).
    Clock::time_point t = Clock::now();
    if (cal != nullptr) {
        PlaneNoise n0;
        if (Status s = noiseFor(cal, burst.frames.front(), &n0); !s.ok()) return s;
        const std::vector<HotPixel> hot = activeHotPixels(*cal, n0, burst.frames.front().iso, burst.frames.front().exposureNs);
        rep.hotPixelsCorrected = correctHotPixels(hot, w, h, used, burst.pixels.data());
    }
    rep.timingsMs.hotPixels = msSince(t);

    // Reference (6.3; M3 D8): grey (pyramid level 0) of the candidates, the first 3 base frames or the 3 nearest the
    // shutter. Their pyramids are kept for alignment.
    t = Clock::now();
    const std::vector<int> candidates = used > 1 ? sel.candidates : std::vector<int>{};
    std::vector<Pyramid> cached(static_cast<size_t>(used));
    std::vector<bool> isCandidate(static_cast<size_t>(used), false);
    std::vector<double> sharp;
    for (int n : candidates) {
        if (Status s = buildPyramid(burst.pixels.data() + frameSize * size_t(n), w, h, budget, &cached[size_t(n)]); !s.ok())
            return s;
        isCandidate[size_t(n)] = true;
        sharp.push_back(sharpness(cached[size_t(n)].levels[0]));
    }
    const int best = used > 1 ? chooseReference(sharp) : 0;
    if (best < 0) return {StatusCode::kInternal, "no reference frame"};
    const int ref = used > 1 ? candidates[size_t(best)] : 0;
    rep.referenceIndex = manifestIndexOf(burst, ref);
    const FrameMetadata& refMeta = burst.frames[size_t(ref)];
    rep.timingsMs.reference = msSince(t);

    PlaneNoise noise;
    if (Status s = noiseFor(cal, refMeta, &noise); !s.ok()) return s;
    rep.noiseSource = noise.source;
    rep.isoUsed = noise.isoUsed;
    rep.clamped = noise.clamped;
    if (noise.clamped) {
        const std::string msg = "ISO " + std::to_string(refMeta.iso) + " is outside the calibration; noise model clamped to ISO " +
                                std::to_string(noise.isoUsed);
        rep.calWarnings.push_back(msg);
        rep.warnings.push_back(msg);
    }

    // The gain map is applied by the finish only; without it the report must not claim shading.
    const ShadingDecision shading = shadingFor(cal);
    rep.shadingApplied = shading.apply && params.produceFinished;
    rep.shadingReason = params.produceFinished ? shading.reason : "finish not run";
    ColourSetup colour;
    if (params.produceFinished) {
        if (Status s = colourFor(refMeta, burst.color, burst.cfa, &colour); !s.ok()) return s;
        rep.whiteBalanceGains = colour.wbPerPosition;
        rep.matrixSource = colour.source;
    }

    // Alignment (6.4): per alternate, its pyramid (cached or built), align, residual statistics, release.
    t = Clock::now();
    const size_t tiles = size_t(gw / 8 + 1) * size_t(gh / 8 + 1);
    std::vector<AlignmentField> fields(static_cast<size_t>(used));
    Tracked records(budget);
    const double refBlack = meanBlack(refMeta);
    if (used > 1) {
        const Pyramid& refPyr = cached[size_t(ref)];
        for (int n = 0; n < used; ++n) {
            if (!records.add(tiles * 8)) return overBudget("alignment record", tiles * 8, budget);
            if (n == ref) {
                fields[size_t(n)] = zeroField(gw, gh);
            } else {
                Pyramid built;
                const Pyramid* alt = &built;
                if (isCandidate[size_t(n)]) {
                    alt = &cached[size_t(n)];
                } else if (Status s = buildPyramid(burst.pixels.data() + frameSize * size_t(n), w, h, budget, &built); !s.ok()) {
                    return s;
                }
                Tracked transient(budget);
                const size_t transientBytes = alignTransientBytes(gw, gh);
                if (!transient.add(transientBytes)) return overBudget("alignment temporaries", transientBytes, budget);
                if (Status s = alignFrame(refPyr, *alt, params.align, noise, refBlack, &fields[size_t(n)]); !s.ok()) return s;
                const ResidualStats st = residualStats(fields[size_t(n)], refPyr.levels[0], noise, refBlack);
                rep.alignment.push_back({manifestIndexOf(burst, n), st.median, st.p90, st.meanOffsetPx, st.maxOffsetPx});
                if (isCandidate[size_t(n)]) cached[size_t(n)] = Pyramid{};
            }
            // The merge needs only the offsets.
            std::vector<float>().swap(fields[size_t(n)].distance);
            records.release(tiles * 4);
        }
    }
    cached.clear();
    rep.timingsMs.align = msSince(t);

    // Merge (6.5), then release the frames and the alignment records.
    t = Clock::now();
    std::optional<Image<float>> mergedOpt = Image<float>::allocate(budget, w, h, 1);
    if (!mergedOpt) return overBudget("merged image", frameSize * sizeof(float), budget);
    Image<float> merged = std::move(*mergedOpt);
    if (used == 1) {
        frameAboveBlack(burst.pixels.data(), refMeta, w, h, &merged);
    } else {
        Tracked mergeCopy(budget);
        const size_t copyBytes = tiles * 4 * size_t(used) + 16 * size_t(used) + 64;   // offsets, blacks, noise
        if (!mergeCopy.add(copyBytes)) return overBudget("merge offsets", copyBytes, budget);
        if (Status s = mergeFrames(burst, fields, ref, noise, params.merge, &merged); !s.ok()) return s;
    }
    rep.framesMerged = used;
    const FrameMetadata refKept = refMeta;   // burst.frames is released below
    std::vector<AlignmentField>().swap(fields);
    records.releaseAll();
    std::vector<uint16_t>().swap(burst.pixels);
    frames.releaseAll();
    rep.timingsMs.merge = msSince(t);

    // Linear output (6.7): DN above black over (white - black), scaled to 16 bits. The gain map is attached only once
    // the finish has applied it (below).
    Tracked linearBytes(budget);
    std::optional<LinearOutput> linear;
    if (params.produceLinear) {
        t = Clock::now();
        const double span = double(refKept.whiteLevel) - meanBlack(refKept);
        if (!std::isfinite(span) || !(span > 0))
            return invalid("white level " + std::to_string(refKept.whiteLevel) + " is not above the black level");
        size_t bytes = frameSize * sizeof(uint16_t);
        if (shading.apply && cal != nullptr) bytes += cal->shading.gains.size() * sizeof(float);
        if (!linearBytes.add(bytes)) return overBudget("linear output", bytes, budget);
        LinearOutput lin;
        lin.width = w;
        lin.height = h;
        lin.pixels.resize(frameSize);
        const float* m = merged.data();
        const double scale = 65535.0 / span;
        for (size_t i = 0; i < frameSize; ++i)
            lin.pixels[i] = uint16_t(std::lround(std::clamp(double(m[i]) * scale, 0.0, 65535.0)));
        linear = std::move(lin);
        rep.timingsMs.finishOutput = msSince(t);
    }

    if (params.produceFinished) {
        t = Clock::now();
        std::optional<Image<float>> rgbOpt = Image<float>::allocate(budget, w, h, 3);
        if (!rgbOpt) return overBudget("linear RGB", frameSize * 3 * sizeof(float), budget);
        Image<float> rgb = std::move(*rgbOpt);
        if (Status s = finishLinear(merged, refKept, burst.cfa, colour, cal, shading, params.finish, &rgb); !s.ok()) return s;
        merged.reset();
        rep.timingsMs.finishLinear = msSince(t);
        if (linear && shading.apply && cal != nullptr) {   // the gains the finish applied: gain^shadingStrength
            ShadingCalibration applied = cal->shading;
            const double strength = params.finish.shadingStrength;
            if (strength != 1.0)
                for (float& g : applied.gains) g = float(std::pow(double(g), strength));
            linear->appliedShading = std::move(applied);
        }

        t = Clock::now();
        FinishedOutput fin;
        double gain = 0;
        if (Status s = toneAndOutput(std::move(rgb), burst.color, params.finish, budget, &fin, &gain); !s.ok()) return s;
        rep.brightnessGain = gain;
        out.finished = std::move(fin);
        rep.timingsMs.toneMap = msSince(t);
    }
    out.linear = std::move(linear);
    return {};
}

}  // namespace

namespace detail {

void keepFirstFrames(BurstInput& burst, int count) {
    const size_t n = size_t(std::max(count, 0));
    const size_t keep = std::min(burst.pixels.size(), size_t(burst.width) * size_t(burst.height) * n);
    if (burst.frames.size() > n) burst.frames.resize(n);
    if (burst.pixels.size() != keep || burst.pixels.capacity() != keep) {
        // An exactly-sized copy of the used frames; the old buffer (every frame given) is freed when kept leaves scope.
        std::vector<uint16_t> kept(burst.pixels.begin(), burst.pixels.begin() + std::ptrdiff_t(keep));
        burst.pixels.swap(kept);
    }
}

void selectFrames(BurstInput& burst, const std::vector<int>& positions, int longPosition, LongFrame* longOut) {
    const size_t frameSize = size_t(burst.width) * size_t(burst.height);
    if (longPosition >= 0 && longOut != nullptr) {
        const auto begin = burst.pixels.begin() + std::ptrdiff_t(frameSize * size_t(longPosition));
        longOut->meta = burst.frames[size_t(longPosition)];
        longOut->pixels.assign(begin, begin + std::ptrdiff_t(frameSize));
    }
    bool prefix = true;
    for (size_t k = 0; k < positions.size(); ++k) prefix = prefix && positions[k] == int(k);
    if (prefix) {
        keepFirstFrames(burst, int(positions.size()));
        return;
    }
    std::vector<FrameMetadata> metas;
    metas.reserve(positions.size());
    std::vector<uint16_t> kept(frameSize * positions.size());
    for (size_t k = 0; k < positions.size(); ++k) {
        const size_t p = size_t(positions[k]);
        metas.push_back(burst.frames[p]);
        std::copy_n(burst.pixels.begin() + std::ptrdiff_t(frameSize * p), frameSize,
                    kept.begin() + std::ptrdiff_t(frameSize * k));
    }
    burst.frames.swap(metas);
    burst.pixels.swap(kept);   // the old buffer (every frame given) is freed when kept leaves scope
}

}  // namespace detail

namespace {

// Sets kInternal without letting an allocation failure escape (the message is dropped if it cannot be built).
void internalError(PipelineOutput& out, const char* what, const char* detail) noexcept {
    out.status.code = StatusCode::kInternal;
    try {
        out.status.message = std::string(what) + (detail != nullptr ? std::string(": ") + detail : std::string());
    } catch (...) {
        out.status.message.clear();
    }
}

}  // namespace

PipelineOutput runPipeline(BurstInput&& burstIn, const Calibration* calibration, const ModeParams& params) {
    PipelineOutput out;
    ReportData rep;
    const Clock::time_point t0 = Clock::now();
    MemoryBudget budget(params.memoryBudgetBytes);
    try {
        BurstInput burst = std::move(burstIn);   // owned here; unused frames freed at once, used ones after the merge
        Run run{burst, calibration, params, budget, rep, out};
        out.status = run.execute();
    } catch (const std::bad_alloc&) {
        internalError(out, "allocation failed", nullptr);
    } catch (const std::exception& e) {
        internalError(out, "internal error", e.what());
    } catch (...) {
        internalError(out, "internal error", nullptr);
    }
    if (!out.status.ok()) {
        out.linear.reset();
        out.finished.reset();
    }
    try {
        if (!out.status.ok()) rep.error = out.status;
        rep.timingsMs.total = msSince(t0);
        rep.trackedPeakBytes = budget.peak();
        out.reportJson = renderReport(rep);
    } catch (...) {
        try {
            out.reportJson = kFallbackReport;
        } catch (...) {
            out.reportJson.clear();
        }
    }
    return out;
}

}  // namespace edgecam
