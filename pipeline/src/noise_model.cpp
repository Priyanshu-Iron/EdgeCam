#include "noise_model.h"

#include <algorithm>
#include <cmath>

namespace edgecam {

namespace {

const char* cfaName(Cfa c) {
    switch (c) {
        case Cfa::kRGGB: return "RGGB";
        case Cfa::kGRBG: return "GRBG";
        case Cfa::kGBRG: return "GBRG";
        case Cfa::kBGGR: return "BGGR";
    }
    return "";
}

Status mismatch(const std::string& key, const std::string& cal, const std::string& burst) {
    return {StatusCode::kCalibrationMismatch,
            "calibration " + key + " " + cal + " does not match the burst's " + burst};
}

double interpPositiveLog(double v0, double v1, double u) {
    if (v0 > 0 && v1 > 0) return std::exp((1 - u) * std::log(v0) + u * std::log(v1));
    return (1 - u) * v0 + u * v1;
}

// dark_p(i, t) per M1 section 6.4.
std::array<double, 4> darkCurrent(const Calibration& cal, int iso, int64_t exposureNs) {
    std::array<double, 4> dark{};
    const DarkCurrentEntry* best = nullptr;
    double bestDist = 0;
    for (const DarkCurrentEntry& e : cal.darkCurrent) {
        if (e.exposuresNs.empty() || e.varianceDn2.size() != e.exposuresNs.size() || e.iso <= 0) continue;
        const double d = std::fabs(std::log2(static_cast<double>(iso)) - std::log2(static_cast<double>(e.iso)));
        if (best == nullptr || d < bestDist) { best = &e; bestDist = d; }
    }
    if (best == nullptr) return dark;
    const auto& ex = best->exposuresNs;
    const size_t n = ex.size();
    const double t = std::min(std::max(static_cast<double>(exposureNs), static_cast<double>(ex.front())),
                              static_cast<double>(ex.back()));
    size_t k = 0;
    while (k + 2 < n && t > static_cast<double>(ex[k + 1])) ++k;
    double w = 0;
    if (n > 1 && ex[k + 1] > ex[k]) {
        w = (t - static_cast<double>(ex[k])) / static_cast<double>(ex[k + 1] - ex[k]);
        w = std::min(std::max(w, 0.0), 1.0);
    }
    const double scale = std::pow(static_cast<double>(iso) / best->iso, 2);
    for (int p = 0; p < 4; ++p) {
        const double v0 = best->varianceDn2[k][p];
        const double v1 = n > 1 ? best->varianceDn2[k + 1][p] : v0;
        const double v = (1 - w) * v0 + w * v1;
        dark[p] = std::max(0.0, v - best->varianceDn2.front()[p]) * scale;
    }
    return dark;
}

}  // namespace

Status checkCalibrationIdentity(const Calibration& cal, const BurstInput& burst, std::vector<std::string>* warnings) {
    if (cal.cameraId != burst.cameraId) return mismatch("cameraId", cal.cameraId, burst.cameraId);
    if (cal.model != burst.model) return mismatch("device.model", cal.model, burst.model);
    if (cal.sensor.width != burst.width) {
        return mismatch("sensor.width", std::to_string(cal.sensor.width), std::to_string(burst.width));
    }
    if (cal.sensor.height != burst.height) {
        return mismatch("sensor.height", std::to_string(cal.sensor.height), std::to_string(burst.height));
    }
    if (cal.sensor.cfa != cfaName(burst.cfa)) return mismatch("sensor.cfa", cal.sensor.cfa, cfaName(burst.cfa));
    if (!burst.frames.empty() && cal.sensor.whiteLevel != burst.frames.front().whiteLevel) {
        return mismatch("sensor.whiteLevel", std::to_string(cal.sensor.whiteLevel),
                        std::to_string(burst.frames.front().whiteLevel));
    }
    if (cal.buildFingerprint != burst.buildFingerprint && warnings != nullptr) {
        warnings->push_back("calibration build fingerprint '" + cal.buildFingerprint +
                            "' differs from the burst's '" + burst.buildFingerprint + "'");
    }
    return {};
}

Status noiseFor(const Calibration* cal, const FrameMetadata& ref, PlaneNoise* out) {
    PlaneNoise n;
    if (cal == nullptr) {
        if (!ref.halNoiseProfile) return {StatusCode::kInvalidInput, "no calibration and no HAL noise profile"};
        const auto& prof = *ref.halNoiseProfile;
        for (int p = 0; p < 4; ++p) {
            const double range = static_cast<double>(ref.whiteLevel) - static_cast<double>(ref.blackLevel[p]);
            n.a[p] = prof[2 * p] * range;
            n.b[p] = prof[2 * p + 1] * range * range;
        }
        n.shape.fill(1);
        n.correlationFactor = 1;
        n.isoUsed = ref.iso;
        n.source = "hal-noise-profile (uncalibrated)";
        *out = n;
        return {};
    }
    if (cal->noise.empty()) return {StatusCode::kInvalidInput, "calibration has no noise entries"};
    const std::vector<NoiseIsoEntry>& e = cal->noise;
    // Both feed the merge's shrinkage A = |D|^2 / (|D|^2 + c N): zero, negative or non-finite values put A outside [0, 1].
    auto positive = [](double v) { return std::isfinite(v) && v > 0; };
    for (const NoiseIsoEntry& entry : e) {
        for (int j = 0; j < 8; ++j)
            if (!positive(entry.noiseShape[size_t(j)]))
                return {StatusCode::kInvalidInput, "calibration noise entry ISO " + std::to_string(entry.iso) + ": noiseShape[" +
                                                       std::to_string(j) + "] " + std::to_string(entry.noiseShape[size_t(j)]) +
                                                       " must be finite and > 0"};
        if (!positive(entry.spatialCorrelationFactor))
            return {StatusCode::kInvalidInput, "calibration noise entry ISO " + std::to_string(entry.iso) +
                                                   ": spatialCorrelationFactor " + std::to_string(entry.spatialCorrelationFactor) +
                                                   " must be finite and > 0"};
    }
    n.source = "calibration";
    auto take = [&](const NoiseIsoEntry& s) {
        n.a = s.a; n.b = s.b; n.shape = s.noiseShape; n.correlationFactor = s.spatialCorrelationFactor; n.isoUsed = s.iso;
    };
    if (ref.iso <= e.front().iso) {
        take(e.front());
        n.clamped = ref.iso < e.front().iso;
    } else if (ref.iso >= e.back().iso) {
        take(e.back());
        n.clamped = ref.iso > e.back().iso;
    } else {
        size_t k = 0;
        while (k + 1 < e.size() && e[k + 1].iso < ref.iso) ++k;
        if (e[k + 1].iso == ref.iso) {
            take(e[k + 1]);
        } else {
            const NoiseIsoEntry &lo = e[k], &hi = e[k + 1];
            const double u = (std::log2(static_cast<double>(ref.iso)) - std::log2(static_cast<double>(lo.iso))) /
                             (std::log2(static_cast<double>(hi.iso)) - std::log2(static_cast<double>(lo.iso)));
            for (int p = 0; p < 4; ++p) {
                n.a[p] = interpPositiveLog(lo.a[p], hi.a[p], u);
                n.b[p] = interpPositiveLog(lo.b[p], hi.b[p], u);
            }
            for (int j = 0; j < 8; ++j) n.shape[j] = (1 - u) * lo.noiseShape[j] + u * hi.noiseShape[j];
            n.correlationFactor = (1 - u) * lo.spatialCorrelationFactor + u * hi.spatialCorrelationFactor;
            n.isoUsed = ref.iso;
        }
    }
    n.dark = darkCurrent(*cal, ref.iso, ref.exposureNs);
    *out = n;
    return {};
}

double pixelVariance(const PlaneNoise& n, int p, double signalDn) {
    return n.a[p] * std::max(signalDn, 0.0) + n.b[p] + n.dark[p];
}

std::vector<HotPixel> activeHotPixels(const Calibration& cal, const PlaneNoise& n, int iso, int64_t exposureNs) {
    std::vector<HotPixel> out;
    const double t = static_cast<double>(exposureNs) * 1e-9;
    const double isoScale = static_cast<double>(iso) / 100.0;
    for (const HotPixel& h : cal.hotPixels) {
        const int p = (h.y & 1) * 2 + (h.x & 1);
        const double excess = isoScale * (h.offsetDn100 + h.rateDnPerS100 * t);
        if (excess > 5 * std::sqrt(n.b[p] + n.dark[p])) out.push_back(h);
    }
    return out;
}

}  // namespace edgecam
