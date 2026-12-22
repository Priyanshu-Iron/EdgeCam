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
//
// Bracket (M3 6.3, 6.4). A fused long frame is tracked (2P) from selection until bracketMerge returns, which stage A
// counts as frame N + 1. The reference pyramid is kept through the base merge (stage A counts two pyramids; the merge
// holds one). Stage C is bracketMerge after the merge: merged, long frame, the field, then per alignment pass l', the
// long pyramid and the aligner's temporaries, then the fused image with both pyramids released (memory.h,
// estimateStageCBytes).
//
// Blur rescue and the sharpestAll rule (M4 spec 6.4, 6.5). With blurRescue.enabled or referenceRule kSharpestAll, every
// used base frame's sharpness is measured after hot pixels (stage R: the frames, the long frame when fused, and
// measureSharpness's grey and band images, released per frame). Rejected frames are then compacted out of the burst in
// place and their tracked bytes released (ruling N3; the vector keeps its capacity until the frames are freed after the
// merge, so for that span the heap holds up to 2P per rejected frame more than is tracked). Weights go to the merge in
// compacted order. Under kSharpestAll the reference is the sharpest kept frame and no candidate pyramids are built; under
// kAuto the candidates are taken from the kept frames (ruling N4).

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
#include "bracket.h"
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
#include "sharpness.h"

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

// Reference candidates under ReferenceRule::kAuto (M2 6.3, M3 D8): the first min(3, |positions|) of positions, or with
// a shutter time the 3 nearest it. Returns indices into positions, ascending.
std::vector<int> autoCandidates(const BurstInput& burst, const std::vector<int>& positions) {
    const size_t nCand = std::min<size_t>(3, positions.size());
    std::vector<int> out;
    if (burst.shutterTimestampNs != 0) {
        // nearestToShutter works on burst positions; map back to indices into positions.
        for (int pos : nearestToShutter(burst, positions, nCand))
            out.push_back(int(std::find(positions.begin(), positions.end(), pos) - positions.begin()));
    } else {
        for (size_t k = 0; k < nCand; ++k) out.push_back(int(k));
    }
    return out;
}

// Ruling N3: keeps the frames at the ascending positions keep, moved to the front of burst.frames and burst.pixels in
// place (no second buffer), and shrinks both to them.
void compactFrames(BurstInput& burst, const std::vector<int>& keep) {
    const size_t frameSize = size_t(burst.width) * size_t(burst.height);
    for (size_t k = 0; k < keep.size(); ++k) {
        const size_t from = size_t(keep[k]);
        if (from == k) continue;   // keep is ascending, so from > k: the blocks never overlap
        std::copy_n(burst.pixels.begin() + std::ptrdiff_t(frameSize * from), frameSize,
                    burst.pixels.begin() + std::ptrdiff_t(frameSize * k));
        burst.frames[k] = std::move(burst.frames[from]);
    }
    burst.pixels.resize(frameSize * keep.size());
    burst.frames.resize(keep.size());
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
    bool fuse = false;            // a long frame is present and params.bracket.enabled: it is kept and fused
    std::vector<int> candidates;  // reference candidates: indices into base (so, after selection, into the kept frames);
                                  // empty under ReferenceRule::kSharpestAll (ruling N4)
};

// The refusals of runPipeline before it consumes the burst; they only read it (checkPipelineInput runs them alone).
struct Checks {
    const BurstInput& burst;
    size_t pixelCount;            // burst.pixels.size() (given apart, so a metadata copy can be checked)
    const Calibration* cal;
    const ModeParams& params;
    ReportData& rep;

    Status run(Selection* sel);
};

struct Run {
    BurstInput& burst;
    const Calibration* cal;
    const ModeParams& params;
    MemoryBudget& budget;
    ReportData& rep;
    PipelineOutput& out;

    Status execute();
};

// Report fields known before the checks: what runPipeline writes for any burst.
void reportBurstIdentity(const BurstInput& burst, ReportData& rep) {
    rep.folder = burst.sourceFolder;
    rep.cameraId = burst.cameraId;
    rep.model = burst.model;
    rep.buildFingerprint = burst.buildFingerprint;
    // framesAvailable counts base frames only (M3 5.1), also when a check fails before the roles are split.
    int baseCount = 0;
    for (const FrameMetadata& m : burst.frames) baseCount += m.role == FrameRole::kBase ? 1 : 0;
    rep.framesAvailable = std::max(burst.framesAvailable, baseCount);
}

// Spec 6.1 step 2 (M2) and M3 6.3 step 1, in their order; nothing is allocated before these pass.
Status Checks::run(Selection* sel) {
    // M4: whether the sharpness stage applies (report "blurRescue" is then written in full).
    rep.blurRescue.requested = params.blurRescue.enabled || params.referenceRule == ReferenceRule::kSharpestAll;
    rep.blurRescue.enabled = params.blurRescue.enabled;
    const int available = int(burst.frames.size());
    if (available < 1) return invalid("no complete frames");
    if (params.maxFrames < 1) return invalid("maxFrames " + std::to_string(params.maxFrames) + " must be at least 1");
    const int w = burst.width, h = burst.height;
    if (w < 16 || h < 16 || w % 2 != 0 || h % 2 != 0)
        return invalid("frame size " + std::to_string(w) + "x" + std::to_string(h) + " must be even and at least 16x16");
    const size_t frameSize = size_t(w) * size_t(h);
    if (pixelCount != frameSize * size_t(available))
        return invalid("pixel count " + std::to_string(pixelCount) + " is not " + std::to_string(available) +
                       " frames of " + std::to_string(w) + "x" + std::to_string(h));

    // Roles: base frames are merged; at most one long frame.
    std::vector<int> bases, longs;
    for (int n = 0; n < available; ++n) (burst.frames[size_t(n)].role == FrameRole::kLong ? longs : bases).push_back(n);
    rep.framesAvailable = std::max(burst.framesAvailable, int(bases.size()));   // base frames only (M3 5.1)
    if (longs.size() > 1)
        return invalid("at most one long frame (frames " + std::to_string(manifestIndexOf(burst, longs[0])) + " and " +
                       std::to_string(manifestIndexOf(burst, longs[1])) + " are long)");
    if (bases.empty()) return invalid("no base frames (only a long frame)");
    sel->longPos = longs.empty() ? -1 : longs.front();
    sel->fuse = sel->longPos >= 0 && params.bracket.enabled;
    // Known from here on, so a later refusal still reports the long frame (nominalRatio follows once it is computed).
    if (sel->longPos >= 0) {
        rep.bracket.present = true;
        rep.bracket.longIndex = manifestIndexOf(burst, sel->longPos);
    }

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

    if (params.reconstruction != "standard") {
        if (sel->fuse || used < 3 || used > 15) return invalid("reconstruction requires 3 to 15 unbracketed frames");
        if (params.reconstruction == "superRes2x" &&
            (!params.produceFinished || params.produceLinear || params.finish.whiteBalance.mode != "hal"))
            return invalid("Super Res requires finished RGB only and camera white balance");
    }
    if (sel->longPos >= 0) {
        const FrameMetadata& l = burst.frames[size_t(sel->longPos)];
        // A zero exposure or ISO makes the ratio inf or NaN; inf would pass minRatio.
        if (l.exposureNs <= 0 || l.iso <= 0 || first.exposureNs <= 0 || first.iso <= 0)
            return invalid("long frame ratio undefined: exposure and ISO must be positive (long frame " +
                           std::to_string(l.manifestIndex) + ": " + std::to_string(l.exposureNs) + " ns at ISO " +
                           std::to_string(l.iso) + ", base frame " + std::to_string(first.manifestIndex) + ": " +
                           std::to_string(first.exposureNs) + " ns at ISO " + std::to_string(first.iso) + ")");
        const double ratio = (double(l.exposureNs) * double(l.iso)) / (double(first.exposureNs) * double(first.iso));
        rep.bracket.nominalRatio = ratio;
        if (!(ratio >= params.bracket.minRatio))   // also refuses NaN
            return invalid("long frame ratio below " + formatG(params.bracket.minRatio) + " (nominal " + formatG(ratio) +
                           ", frame " + std::to_string(l.manifestIndex) + ")");
    }

    // Reference candidates: the first 3 base frames used, or the 3 nearest the shutter; none under sharpestAll (M4: the
    // sharpest kept frame, chosen after the sharpness stage). With blur rescue, runPipeline takes the auto candidates
    // again from the kept frames (ruling N4); these decide only the HAL profile check below, which N5 then widens.
    if (params.referenceRule == ReferenceRule::kSharpestAll) {
        rep.referenceRule = "sharpestAll";
    } else {
        sel->candidates = autoCandidates(burst, sel->base);
        rep.referenceRule = byShutter ? "nearestShutter3" : "first3";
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
        // M4 (ruling N5): blur rescue and the sharpestAll rule measure every used base frame's noise floor from its
        // own HAL profile, so each of them needs one.
        if (params.blurRescue.enabled || params.referenceRule == ReferenceRule::kSharpestAll) {
            for (int pos : sel->base) {
                const FrameMetadata& m = burst.frames[size_t(pos)];
                if (!m.halNoiseProfile)
                    return invalid("no calibration and no HAL noise profile (frame " +
                                   std::to_string(manifestIndexOf(burst, pos)) + ")");
            }
        }
        // The long frame's noise comes from its own profile (fusion weights it by it).
        if (sel->fuse && !burst.frames[size_t(sel->longPos)].halNoiseProfile)
            return invalid("no calibration and no HAL noise profile (frame " +
                           std::to_string(burst.frames[size_t(sel->longPos)].manifestIndex) + ")");
    }

    // A long frame that is not fused is dropped at selection and not counted.
    const int longCount = sel->fuse ? 1 : 0;
    const size_t estimate = estimatePeakBytes(w, h, used, longCount, params);
    rep.estimatedPeakBytes = estimate;
    if (estimate > params.memoryBudgetBytes) {
        const int fit = std::min({maxFramesWithinBudget(w, h, longCount, params), params.maxFrames, int(bases.size())});
        std::string msg = "estimated peak " + std::to_string(estimate) + " bytes for " + std::to_string(used) + " frames" +
                          (longCount > 0 ? std::string(" and a long frame") : std::string()) + " of " + std::to_string(w) +
                          "x" + std::to_string(h) + " exceeds the memory budget of " +
                          std::to_string(params.memoryBudgetBytes) + " bytes; the budget fits at most " +
                          std::to_string(fit) + " frames" + (longCount > 0 ? std::string(" with the long frame") : std::string());
        if (longCount > 0) {
            // Whether dropping the long frame (bracketing off) would let this run fit; useful when stage B or C alone
            // is over the budget and no base frame count fits with the long frame.
            const size_t without = estimatePeakBytes(w, h, used, 0, params);
            msg += without <= params.memoryBudgetBytes
                       ? "; with bracketing off it would fit (estimated peak " + std::to_string(without) + " bytes)"
                       : "; with bracketing off it would not fit either (estimated peak " + std::to_string(without) +
                             " bytes)";
        }
        return {StatusCode::kBudgetExceeded, msg};
    }
    return {};
}

Status Run::execute() {
    reportBurstIdentity(burst, rep);
    // Report indices are manifest indices; a frame not from a folder is known by its position at entry.
    for (size_t n = 0; n < burst.frames.size(); ++n)
        if (burst.frames[n].manifestIndex < 0) burst.frames[n].manifestIndex = int(n);
    Selection sel;
    if (Status s = Checks{burst, burst.pixels.size(), cal, params, rep}.run(&sel); !s.ok()) return s;
    int used = int(sel.base.size());

    const int w = burst.width, h = burst.height, gw = w / 2, gh = h / 2;
    const size_t frameSize = size_t(w) * size_t(h);
    // Only the frames used take part; the others are freed now, before anything is tracked. A long frame that is fused
    // goes into a buffer of its own, so the merge sees base frames only; one that is not (bracket.enabled false) is
    // freed with the dropped frames.
    detail::LongFrame longFrame;
    detail::selectFrames(burst, sel.base, sel.fuse ? sel.longPos : -1, &longFrame);
    Tracked frames(budget);
    if (!frames.add(burst.pixels.size() * sizeof(uint16_t))) return overBudget("frames", burst.pixels.size() * 2, budget);
    Tracked longBytes(budget);
    if (!longBytes.add(longFrame.pixels.size() * sizeof(uint16_t)))
        return overBudget("long frame", longFrame.pixels.size() * 2, budget);

    // The long frame's noise at its own ISO and exposure (its own HAL profile when uncalibrated): hot pixels and fusion.
    PlaneNoise longNoise;
    if (sel.fuse)
        if (Status s = noiseFor(cal, longFrame.meta, &longNoise); !s.ok()) return s;

    // Hot pixels (6.2; M3 6.3 step 3), in place before anything else. The base frames at the burst's ISO and exposure
    // (frame 0; all agree within 1 %), the long frame at its own. Counted separately (positions, the M2 unit).
    Clock::time_point t = Clock::now();
    if (cal != nullptr) {
        PlaneNoise n0;
        if (Status s = noiseFor(cal, burst.frames.front(), &n0); !s.ok()) return s;
        const std::vector<HotPixel> hot = activeHotPixels(*cal, n0, burst.frames.front().iso, burst.frames.front().exposureNs);
        rep.hotPixelsCorrected = correctHotPixels(hot, w, h, used, burst.pixels.data());
        if (sel.fuse) {
            const std::vector<HotPixel> hotLong = activeHotPixels(*cal, longNoise, longFrame.meta.iso, longFrame.meta.exposureNs);
            rep.hotPixelsCorrectedLong = correctHotPixels(hotLong, w, h, 1, longFrame.pixels.data());
        }
    }
    rep.timingsMs.hotPixels = msSince(t);

    // Sharpness, blur rescue and the sharpestAll choice (M4 spec 6.4; stage R). Each frame's noise floor is the noise
    // model at its own ISO and exposure (its own HAL profile when uncalibrated, ruling N5).
    const bool sharpestAll = params.referenceRule == ReferenceRule::kSharpestAll;
    std::vector<float> weights(static_cast<size_t>(used), 1.0f);   // per used frame, compacted order (ruling N3)
    std::vector<int> candidates = sel.candidates;                  // indices into the frames merged
    int sharpestPos = -1;                                          // kSharpestAll: the reference's position
    if (rep.blurRescue.requested) {
        t = Clock::now();
        std::vector<FrameSharpness> measured(static_cast<size_t>(used));
        for (int n = 0; n < used; ++n) {
            PlaneNoise frameNoise;
            if (Status s = noiseFor(cal, burst.frames[size_t(n)], &frameNoise); !s.ok()) return s;
            if (Status s = measureSharpness(burst, n, frameNoise, frameNoise.correlationFactor, budget, &measured[size_t(n)]);
                !s.ok())
                return s;
        }
        // The decision, also with the rescue off: its skip test says whether the noise-corrected energy carries detail,
        // which is what sharpestAll ranks by (spec 6.4 step 4; the raw energy only when the detail is below noise).
        const BlurDecision probe = decideBlurRescue(std::move(measured), params.blurRescue);
        BlurDecision decision = probe;
        if (!params.blurRescue.enabled) {
            for (FrameSharpness& f : decision.frames) {
                f.weight = 1;
                f.rejected = false;
            }
            decision.applied = false;
            decision.skippedReason = "disabled";
        }
        if (sharpestAll) {
            BlurDecision ranking = decision;   // eligibility from rejected; corrected unless the detail is below noise
            ranking.applied = probe.applied;
            const int pos = sharpestReference(ranking);   // a position in decision.frames, i.e. in burst.frames
            if (pos < 0 || pos >= used) return {StatusCode::kInternal, "no reference frame among the kept frames"};
            sharpestPos = pos;
            rep.referenceIndex = manifestIndexOf(burst, pos);   // position -> manifest index (ruling N21)
        }

        BlurRescueReport& br = rep.blurRescue;
        br.decided = true;
        br.applied = decision.applied;
        br.skippedReason = decision.skippedReason;
        std::vector<int> kept;
        for (int n = 0; n < used; ++n) {
            const FrameSharpness& f = decision.frames[size_t(n)];
            br.frames.push_back({f.index, f.energy, f.noise, f.corrected, f.relative, f.weight, f.rejected});
            if (f.rejected) {
                ++br.rejectedCount;
            } else {
                kept.push_back(n);
            }
        }
        if (kept.empty()) return {StatusCode::kInternal, "blur rescue kept no frame"};

        // Ruling N3: rejected frames leave the burst now; weights and the reference follow the compaction. Their tracked
        // bytes are released though burst.pixels keeps its capacity until it is freed after the merge; the budget still
        // holds, since the estimate checked before any allocation counts all N used frames in stage A (real heap =
        // tracked + 2 r P <= stage A(N - r) + 2 r P <= stage A(N)), and stages B and C run after the frames are freed.
        std::vector<float> keptWeights;
        for (int n : kept) keptWeights.push_back(float(decision.frames[size_t(n)].weight));
        if (int(kept.size()) < used) {
            compactFrames(burst, kept);
            frames.release(frameSize * sizeof(uint16_t) * size_t(used - int(kept.size())));
            if (sharpestPos >= 0) sharpestPos = int(std::find(kept.begin(), kept.end(), sharpestPos) - kept.begin());
            used = int(kept.size());
            std::vector<int> positions(static_cast<size_t>(used));
            for (int k = 0; k < used; ++k) positions[size_t(k)] = k;
            if (!sharpestAll) candidates = autoCandidates(burst, positions);   // ruling N4: kept frames only
        }
        weights = std::move(keptWeights);
        rep.timingsMs.sharpness = msSince(t);
    }

    // Reference (6.3; M3 D8): grey (pyramid level 0) of the candidates, the first 3 base frames or the 3 nearest the
    // shutter. Their pyramids are kept for alignment; the reference's is kept for bracket fusion too (built here for a
    // single base frame). Under sharpestAll (M4) the reference is already chosen and only its pyramid is built.
    t = Clock::now();
    std::vector<Pyramid> cached(static_cast<size_t>(used));
    std::vector<bool> isCandidate(static_cast<size_t>(used), false);
    int ref = 0;
    if (sharpestAll) {
        ref = sharpestPos;
        if (ref < 0 || ref >= used) return {StatusCode::kInternal, "no reference frame"};
        if (used > 1 || sel.fuse)
            if (Status s = buildPyramid(burst.pixels.data() + frameSize * size_t(ref), w, h, budget, &cached[size_t(ref)]);
                !s.ok())
                return s;
    } else {
        if (used == 1) candidates.clear();
        std::vector<double> sharp;
        for (int n : candidates) {
            if (Status s = buildPyramid(burst.pixels.data() + frameSize * size_t(n), w, h, budget, &cached[size_t(n)]); !s.ok())
                return s;
            isCandidate[size_t(n)] = true;
            sharp.push_back(sharpness(cached[size_t(n)].levels[0]));
        }
        const int best = used > 1 ? chooseReference(sharp) : 0;
        if (best < 0) return {StatusCode::kInternal, "no reference frame"};
        ref = used > 1 ? candidates[size_t(best)] : 0;
        if (sel.fuse && used == 1)
            if (Status s = buildPyramid(burst.pixels.data(), w, h, budget, &cached[0]); !s.ok()) return s;
    }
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
        rep.matrixSource = colour.source;
    }

    const bool sr = params.reconstruction == "superRes2x";
    const bool astro = params.reconstruction == "astro";
    rep.reconstruction.mode = params.reconstruction;
    if ((sr || astro) && used < 3) return invalid("too few usable frames for reconstruction");
    // Alignment (6.4): per alternate, its pyramid (cached or built), align, residual statistics, release.
    t = Clock::now();
    const size_t tiles = size_t(gw / 8 + 1) * size_t(gh / 8 + 1);
    std::vector<AlignmentField> fields(static_cast<size_t>(used));
    Tracked records(budget);
    const double refBlack = meanBlack(refMeta);
    std::vector<std::vector<Shift>> flow;
    if (sr) {
        const size_t bytes = tiles * sizeof(Shift) * size_t(used);
        if (!records.add(bytes)) return overBudget("subpixel motion", bytes, budget);
        flow.resize(size_t(used));
        for (auto& f : flow) f.resize(tiles);
    }
    if (used > 1 && !astro) {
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
                if (sr) {
                    const auto& field = fields[size_t(n)];
                    const float sigma = float(std::sqrt(pixelVariance(noise, 0, 32))) / 2;
                    for (int j = 0; j < field.tilesY; ++j) for (int i = 0; i < field.tilesX; ++i) {
                        const size_t k = size_t(j * field.tilesX + i);
                        flow[size_t(n)][k] = refineShift(refPyr.levels[0], alt->levels[0], 8*i, 8*j,
                                                        field.offsets[k], field.offsets[tiles+k], sigma);
                    }
                }
                const ResidualStats st = residualStats(fields[size_t(n)], refPyr.levels[0], noise, refBlack);
                rep.alignment.push_back({manifestIndexOf(burst, n), st.median, st.p90, st.meanOffsetPx, st.maxOffsetPx});
                if (isCandidate[size_t(n)]) cached[size_t(n)] = Pyramid{};
            }
            // The merge needs only the offsets.
            std::vector<float>().swap(fields[size_t(n)].distance);
            records.release(tiles * 4);
        }
    }
    // The reference pyramid stays for bracket fusion (stage A counts two pyramids; the merge needs neither).
    Pyramid refPyr;
    if (sel.fuse) refPyr = std::move(cached[size_t(ref)]);
    cached.clear();
    rep.timingsMs.align = msSince(t);

    // Merge (6.5), then release the frames and the alignment records.
    t = Clock::now();
    std::optional<Image<float>> mergedOpt = Image<float>::allocate(budget, w, h, 1);
    if (!mergedOpt) return overBudget("merged image", frameSize * sizeof(float), budget);
    Image<float> merged = std::move(*mergedOpt);
    Image<float> resolved;
    if (sr) {
        auto rgb = Image<float>::allocate(budget, w, h, 3);
        if (!rgb) return overBudget("Super Res RGB", frameSize * 12, budget);
        resolved = std::move(*rgb);
        const auto* grid = shading.apply && cal ? &cal->shading : nullptr;
        if (Status s = superResolve(burst, flow, weights, colour, grid, params.finish.shadingStrength,
                                    refMeta.whiteLevel - refBlack, resolved, rep.reconstruction); !s.ok()) return s;
        flow.clear();
        if (rep.reconstruction.diverseFraction < 0.25)
            rep.warnings.push_back("Limited subpixel movement: reduced Super Res detail");
    } else if (astro) {
        if (Status s = stackSky(burst, ref, noise, budget, merged, rep.reconstruction); !s.ok()) return s;
        if (rep.reconstruction.registered < used - 1)
            rep.warnings.push_back("Insufficient star matches on some frames: used fixed tripod alignment");
    } else if (used == 1) {
        frameAboveBlack(burst.pixels.data(), refMeta, w, h, &merged);
    } else {
        Tracked mergeCopy(budget);
        const size_t copyBytes = tiles * 4 * size_t(used) + 16 * size_t(used) + 64;   // offsets, blacks, noise
        if (!mergeCopy.add(copyBytes)) return overBudget("merge offsets", copyBytes, budget);
        if (Status s = mergeFrames(burst, fields, ref, noise, params.merge, weights, &merged); !s.ok()) return s;
    }
    rep.framesMerged = used;
    rep.blurRescue.framesMerged = used;
    const FrameMetadata refKept = refMeta;   // burst.frames is released below
    std::vector<AlignmentField>().swap(fields);
    records.releaseAll();
    std::vector<uint16_t>().swap(burst.pixels);
    frames.releaseAll();
    rep.timingsMs.merge = msSince(t);

    // Bracket fusion (M3 6.3 step 6): normalise, align against the reference pyramid, measure the ratio, fuse into merged
    // (base units). bracketMerge releases the reference pyramid after alignment; the long frame goes right after.
    if (sel.fuse) {
        BracketInputs in;
        in.merged = &merged;
        in.longFrame = longFrame.pixels.data();
        in.longMeta = &longFrame.meta;
        in.refMeta = &refKept;
        in.width = w;
        in.height = h;
        in.refPyramid = &refPyr;
        in.baseNoise = &noise;
        in.longNoise = &longNoise;
        in.baseFrames = used;
        BracketStats st;
        if (Status s = bracketMerge(in, params.bracket, params.align, budget, &st); !s.ok()) return s;
        refPyr = Pyramid{};
        std::vector<uint16_t>().swap(longFrame.pixels);
        longBytes.releaseAll();
        BracketReport& br = rep.bracket;
        br.used = true;
        br.nominalRatio = st.nominalRatio;
        br.measuredRatio = st.measuredRatio;
        br.ratioUsed = st.ratioUsed;
        br.ratioSource = st.ratioSource;
        br.longWeightFraction = st.longWeightFraction;
        br.clippedFraction = st.clippedFraction;
        br.motionRejectedFraction = st.motionRejectedFraction;
        br.seeded = st.seeded;
        br.realigned = st.realigned;
        br.alignPasses = st.alignPasses;
        br.converged = st.converged;
        rep.timingsMs.bracketAlign = st.alignMs;
        rep.timingsMs.bracketFuse = st.fuseMs;
        for (const std::string& wmsg : st.warnings) rep.warnings.push_back(wmsg);
    }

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
        rep.whiteBalanceMode = params.finish.whiteBalance.mode;
        rep.whiteBalance = nightWhiteBalance(merged, burst.cfa, refKept.whiteLevel, meanBlack(refKept),
                                             refKept.neutral, params.finish.whiteBalance);
        const auto& wb = *rep.whiteBalance;
        if (rep.whiteBalanceMode == "night") applyWhiteBalanceGains(wb.gains, burst.cfa, &colour);
        rep.whiteBalanceGains = colour.wbPerPosition;
        rep.warnings.insert(rep.warnings.end(), wb.warnings.begin(), wb.warnings.end());
        Image<float> rgb = std::move(resolved);
        if (!sr) {
            auto rgbOpt = Image<float>::allocate(budget, w, h, 3);
            if (!rgbOpt) return overBudget("linear RGB", frameSize * 3 * sizeof(float), budget);
            rgb = std::move(*rgbOpt);
            if (Status s = finishLinear(merged, refKept, burst.cfa, colour, cal, shading, params.finish, &rgb); !s.ok()) return s;
        }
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
        ToneOutput tone;
        if (Status s = toneAndOutput(std::move(rgb), burst.color, params.finish, params.gainMap, budget, &tone, refKept); !s.ok())
            return s;
        rep.brightnessGain = tone.gainUsed;
        rep.night = std::move(tone.night);
        if (rep.night) rep.warnings.insert(rep.warnings.end(), rep.night->warnings.begin(), rep.night->warnings.end());
        rep.timingsMs.nightAdjust = tone.nightAdjustMs;
        out.finished = std::move(tone.finished);
        rep.timingsMs.toneMap = msSince(t) - tone.gainMapMs - tone.nightAdjustMs;
        rep.timingsMs.gainMap = tone.gainMapMs;
        if (tone.gainMap) {
            size_t boosted = 0;
            for (uint8_t v : tone.gainMap->values) boosted += v > 0;
            rep.gainMap.width = tone.gainMap->width;
            rep.gainMap.height = tone.gainMap->height;
            rep.gainMap.fractionBoosted = tone.gainMap->values.empty() ? 0.0 : double(boosted) / double(tone.gainMap->values.size());
            out.gainMap = std::move(tone.gainMap);
        }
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
        // The frame shares burst.pixels with the base frames, so its pixels can only leave by a copy into an exactly
        // sized buffer; the shared buffer is freed below, before this returns, so afterwards the frame exists once.
        longOut->meta = std::move(burst.frames[size_t(longPosition)]);
        std::vector<uint16_t>(begin, begin + std::ptrdiff_t(frameSize)).swap(longOut->pixels);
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
    rep.gainMap.enabled = params.gainMap.enabled;
    rep.gainMap.maxBoost = params.gainMap.maxBoost;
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
        out.gainMap.reset();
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

Status checkPipelineInput(const BurstInput& burst, const Calibration* calibration, const ModeParams& params,
                          std::string* reportJson) {
    Status status;
    try {
        ReportData rep;
        rep.gainMap.enabled = params.gainMap.enabled;
        rep.gainMap.maxBoost = params.gainMap.maxBoost;
        reportBurstIdentity(burst, rep);
        Selection sel;
        bool stamped = true;
        for (const FrameMetadata& m : burst.frames) stamped = stamped && m.manifestIndex >= 0;
        if (stamped) {
            status = Checks{burst, burst.pixels.size(), calibration, params, rep}.run(&sel);
        } else {
            // runPipeline names a frame without a manifestIndex by its position; check a metadata copy stamped so.
            BurstInput meta;
            meta.cameraId = burst.cameraId; meta.model = burst.model; meta.buildFingerprint = burst.buildFingerprint;
            meta.sourceFolder = burst.sourceFolder; meta.width = burst.width; meta.height = burst.height;
            meta.cfa = burst.cfa; meta.frames = burst.frames; meta.color = burst.color;
            meta.framesAvailable = burst.framesAvailable; meta.shutterTimestampNs = burst.shutterTimestampNs;
            for (size_t n = 0; n < meta.frames.size(); ++n)
                if (meta.frames[n].manifestIndex < 0) meta.frames[n].manifestIndex = int(n);
            status = Checks{meta, burst.pixels.size(), calibration, params, rep}.run(&sel);
        }
        if (reportJson != nullptr) {
            if (!status.ok()) rep.error = status;
            *reportJson = renderReport(rep);
        }
    } catch (...) {
        status.code = StatusCode::kInternal;
        status.message.clear();   // a std::string assignment could throw again; the code says enough
        if (reportJson != nullptr) {
            try {
                *reportJson = kFallbackReport;
            } catch (...) {
                reportJson->clear();
            }
        }
    }
    return status;
}

}  // namespace edgecam
