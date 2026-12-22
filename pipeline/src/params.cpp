#include "edgecam/params.h"

#include <cmath>
#include <cstdio>
#include <functional>
#include <limits>
#include <new>
#include <type_traits>
#include <utility>
#include <vector>

#include <nlohmann/json.hpp>

namespace edgecam {
namespace {

using nlohmann::json;

// Thrown inside this file only; applyParamsJson turns it into a Status.
struct ParamError {
    std::string message;
};

[[noreturn]] void bad(const std::string& path, const std::string& what) { throw ParamError{path + ": " + what}; }

std::string join(const std::string& prefix, const std::string& key) { return prefix.empty() ? key : prefix + "." + key; }

template <class T>
void setNumber(const json& v, const std::string& path, T* dst) {
    if (!v.is_number()) bad(path, "expected a number");
    const double d = v.get<double>();
    if (!std::isfinite(d)) bad(path, "expected a finite number");
    if constexpr (std::is_integral_v<T>) {
        if (!v.is_number_integer() || d < 0 || d > 9.0e15) bad(path, "expected a non-negative integer");
        const int64_t i = v.get<int64_t>();
        if constexpr (sizeof(T) < sizeof(int64_t)) {
            if (i > int64_t(std::numeric_limits<T>::max())) bad(path, "out of range");
        }
        *dst = static_cast<T>(i);
    } else {
        *dst = static_cast<T>(d);
    }
}

void setBool(const json& v, const std::string& path, bool* dst) {
    if (!v.is_boolean()) bad(path, "expected true or false");
    *dst = v.get<bool>();
}

using Setter = std::function<void(const json&, const std::string&)>;

void applyObject(const json& obj, const std::string& prefix, const std::string& what,
                 const std::vector<std::pair<std::string, Setter>>& fields) {
    if (!obj.is_object()) bad(prefix.empty() ? "(top level)" : prefix, "expected an object for " + what);
    for (auto it = obj.begin(); it != obj.end(); ++it) {
        bool found = false;
        for (const auto& f : fields) {
            if (f.first == it.key()) {
                f.second(it.value(), join(prefix, it.key()));
                found = true;
                break;
            }
        }
        if (!found) throw ParamError{"unknown parameter " + join(prefix, it.key())};
    }
}

void applyParams(const json& j, ModeParams* p) {
    auto num = [](auto* dst) -> Setter { return [dst](const json& v, const std::string& path) { setNumber(v, path, dst); }; };
    auto flag = [](bool* dst) -> Setter { return [dst](const json& v, const std::string& path) { setBool(v, path, dst); }; };
    applyObject(j, "", "ModeParams",
                {{"maxFrames", num(&p->maxFrames)},
                 {"reconstruction", [p](const json& v, const std::string& path) {
                      if (!v.is_string()) bad(path, "expected a string");
                      p->reconstruction = v.get<std::string>();
                  }},
                 {"memoryBudgetBytes", num(&p->memoryBudgetBytes)},
                 {"produceLinear", flag(&p->produceLinear)},
                 {"produceFinished", flag(&p->produceFinished)},
                 {"align", [p, num](const json& v, const std::string& path) {
                      applyObject(v, path, "AlignParams",
                                  {{"searchRadiusCoarse", num(&p->align.searchRadiusCoarse)},
                                   {"searchRadiusFine", num(&p->align.searchRadiusFine)}});
                  }},
                 {"merge", [p, num](const json& v, const std::string& path) {
                      applyObject(v, path, "MergeParams",
                                  {{"temporalStrength", num(&p->merge.temporalStrength)},
                                   {"spatialStrength", num(&p->merge.spatialStrength)}});
                  }},
                 {"finish", [p, num, flag](const json& v, const std::string& path) {
                      applyObject(v, path, "FinishParams",
                                  {{"brightnessRule", [p](const json& rule, const std::string& key) {
                                        if (!rule.is_string()) bad(key, "expected a string");
                                        p->finish.brightnessRule = rule.get<std::string>();
                                    }},
                                   {"night", [p, num, flag](const json& obj, const std::string& key) {
                                        auto& n = p->finish.night;
                                        applyObject(obj, key, "NightToneParams", {
                                            {"enabled", flag(&n.enabled)},
                                            {"key", [&n](const json& k, const std::string& field) {
                                                if (k.is_null()) n.key.reset();
                                                else setNumber(k, field, &n.key.emplace());
                                            }},
                                            {"keyBright", num(&n.keyBright)}, {"keyDark", num(&n.keyDark)},
                                            {"evBright", num(&n.evBright)}, {"evDark", num(&n.evDark)},
                                            {"blackPercentile", num(&n.blackPercentile)}, {"blackMax", num(&n.blackMax)},
                                            {"chromaSigma", num(&n.chromaSigma)}, {"shadowSatMin", num(&n.shadowSatMin)},
                                            {"shadowKnee", num(&n.shadowKnee)}});
                                    }},
                                   {"whiteBalance", [p, num](const json& obj, const std::string& key) {
                                        auto& w = p->finish.whiteBalance;
                                        applyObject(obj, key, "WhiteBalanceParams", {
                                            {"mode", [&w](const json& m, const std::string& field) {
                                                if (!m.is_string()) bad(field, "expected a string");
                                                w.mode = m.get<std::string>();
                                            }},
                                            {"blend", num(&w.blend)}, {"retainCast", num(&w.retainCast)},
                                            {"minkowskiP", num(&w.minkowskiP)}, {"minSignal", num(&w.minSignal)},
                                            {"maxSignal", num(&w.maxSignal)}, {"minBlockFraction", num(&w.minBlockFraction)}});
                                    }},
                                   {"brightness", [p](const json& b, const std::string& bp) {
                                        if (b.is_null()) {
                                            p->finish.brightness.reset();
                                        } else {
                                            double d = 0;
                                            setNumber(b, bp, &d);
                                            p->finish.brightness = d;
                                        }
                                    }},
                                   {"maxAutoGain", num(&p->finish.maxAutoGain)},
                                   {"compression", num(&p->finish.compression)},
                                   {"contrast", num(&p->finish.contrast)},
                                   {"sharpenAmount", num(&p->finish.sharpenAmount)},
                                   {"sharpenSigma", num(&p->finish.sharpenSigma)},
                                   {"shadingStrength", num(&p->finish.shadingStrength)}});
                  }},
                 {"bracket", [p, num, flag](const json& v, const std::string& path) {
                      applyObject(v, path, "BracketParams",
                                  {{"enabled", flag(&p->bracket.enabled)},
                                   {"clipFraction", num(&p->bracket.clipFraction)},
                                   {"motionSigma", num(&p->bracket.motionSigma)},
                                   {"ratioTolerance", num(&p->bracket.ratioTolerance)},
                                   {"minRatio", num(&p->bracket.minRatio)}});
                  }},
                 {"gainMap", [p, num, flag](const json& v, const std::string& path) {
                      applyObject(v, path, "GainMapParams",
                                  {{"enabled", flag(&p->gainMap.enabled)},
                                   {"maxBoost", num(&p->gainMap.maxBoost)},
                                   {"downscale", num(&p->gainMap.downscale)},
                                   {"epsilon", num(&p->gainMap.epsilon)}});
                  }},
                 {"referenceRule", [p](const json& v, const std::string&) {
                      if (v.is_string() && v == "auto") p->referenceRule = ReferenceRule::kAuto;
                      else if (v.is_string() && v == "sharpestAll") p->referenceRule = ReferenceRule::kSharpestAll;
                      else throw ParamError{"referenceRule must be auto or sharpestAll"};
                  }},
                 {"blurRescue", [p, num, flag](const json& v, const std::string& path) {
                      applyObject(v, path, "BlurRescueParams",
                                  {{"enabled", flag(&p->blurRescue.enabled)},
                                   {"rejectBelow", num(&p->blurRescue.rejectBelow)},
                                   {"fullAbove", num(&p->blurRescue.fullAbove)},
                                   {"minFrames", num(&p->blurRescue.minFrames)},
                                   {"floorWeight", num(&p->blurRescue.floorWeight)},
                                   {"minDetailRatio", num(&p->blurRescue.minDetailRatio)}});
                  }}});
}

std::string fmt(double v) {
    char buf[32];
    std::snprintf(buf, sizeof buf, "%g", v);
    return buf;
}

Status invalidField(const char* field, double value, const char* rule) {
    return {StatusCode::kInvalidInput, std::string(field) + " " + fmt(value) + " must be " + rule};
}

}  // namespace

Status validateModeParams(const ModeParams& p) {
    if (p.reconstruction != "standard" && p.reconstruction != "superRes2x" && p.reconstruction != "astro")
        return {StatusCode::kInvalidInput, "unknown reconstruction mode"};
    const auto& w = p.finish.whiteBalance;
    if (w.mode != "hal" && w.mode != "night")
        return {StatusCode::kInvalidInput, "whiteBalance.mode must be hal or night"};
    auto fraction = [](double v) { return v >= 0 && v <= 1; };
    if (p.finish.brightnessRule != "median" && p.finish.brightnessRule != "logAverage")
        return {StatusCode::kInvalidInput, "finish.brightnessRule must be median or logAverage"};
    const auto& n = p.finish.night;
    auto positive = [](double v) { return std::isfinite(v) && v > 0; };
    if (n.key && !positive(*n.key)) return invalidField("finish.night.key", *n.key, "positive");
    if (!positive(n.keyBright)) return invalidField("finish.night.keyBright", n.keyBright, "positive");
    if (!positive(n.keyDark)) return invalidField("finish.night.keyDark", n.keyDark, "positive");
    if (!std::isfinite(n.evDark) || !std::isfinite(n.evBright) || n.evBright <= n.evDark)
        return {StatusCode::kInvalidInput, "finish.night.evBright must exceed evDark and both must be finite"};
    if (!fraction(n.blackPercentile)) return invalidField("finish.night.blackPercentile", n.blackPercentile, "in [0, 1]");
    if (!(n.blackMax >= 0 && n.blackMax < 1 && float(n.blackMax) < 1))
        return invalidField("finish.night.blackMax", n.blackMax, "in [0, 1)");
    if (!(n.chromaSigma >= 0 && n.chromaSigma <= 16))
        return invalidField("finish.night.chromaSigma", n.chromaSigma, "in [0, 16]");
    if (!fraction(n.shadowSatMin)) return invalidField("finish.night.shadowSatMin", n.shadowSatMin, "in [0, 1]");
    if (!positive(n.shadowKnee) || !(float(n.shadowKnee) > 0))
        return invalidField("finish.night.shadowKnee", n.shadowKnee, "positive");
    if (!fraction(w.blend)) return invalidField("whiteBalance.blend", w.blend, "in [0, 1]");
    if (!fraction(w.retainCast)) return invalidField("whiteBalance.retainCast", w.retainCast, "in [0, 1]");
    if (!fraction(w.minBlockFraction)) return invalidField("whiteBalance.minBlockFraction", w.minBlockFraction, "in [0, 1]");
    if (!fraction(w.minSignal) || !fraction(w.maxSignal) || w.minSignal >= w.maxSignal)
        return {StatusCode::kInvalidInput, "whiteBalance requires 0 <= minSignal < maxSignal <= 1"};
    if (!(std::isfinite(w.minkowskiP) && w.minkowskiP >= 1))
        return invalidField("whiteBalance.minkowskiP", w.minkowskiP, ">= 1");
    const BracketParams& b = p.bracket;
    const GainMapParams& g = p.gainMap;
    if (!(std::isfinite(b.clipFraction) && b.clipFraction > 0 && b.clipFraction <= 1))
        return invalidField("bracket.clipFraction", b.clipFraction, "in (0, 1]");
    if (!(std::isfinite(b.motionSigma) && b.motionSigma > 0)) return invalidField("bracket.motionSigma", b.motionSigma, "> 0");
    if (!(std::isfinite(b.ratioTolerance) && b.ratioTolerance >= 0))
        return invalidField("bracket.ratioTolerance", b.ratioTolerance, ">= 0");
    if (!(std::isfinite(b.minRatio) && b.minRatio > 1)) return invalidField("bracket.minRatio", b.minRatio, "> 1");
    if (!(std::isfinite(g.maxBoost) && g.maxBoost > 1)) return invalidField("gainMap.maxBoost", g.maxBoost, "> 1");
    if (!(g.downscale >= 1)) return invalidField("gainMap.downscale", g.downscale, ">= 1");
    if (!(std::isfinite(g.epsilon) && g.epsilon > 0)) return invalidField("gainMap.epsilon", g.epsilon, "> 0");
    const BlurRescueParams& r = p.blurRescue;   // M4 (ruling N22)
    if (!(std::isfinite(r.rejectBelow) && r.rejectBelow >= 0 && r.rejectBelow < 1))
        return invalidField("blurRescue.rejectBelow", r.rejectBelow, "in [0, 1)");
    if (!std::isfinite(r.fullAbove)) return invalidField("blurRescue.fullAbove", r.fullAbove, "finite");
    if (!(r.fullAbove > r.rejectBelow)) return {StatusCode::kInvalidInput, "blurRescue.fullAbove must exceed rejectBelow"};
    if (!(r.fullAbove <= 1)) return invalidField("blurRescue.fullAbove", r.fullAbove, "<= 1");
    if (!(r.minFrames >= 1)) return invalidField("blurRescue.minFrames", r.minFrames, ">= 1");
    if (!(std::isfinite(r.floorWeight) && r.floorWeight > 0 && r.floorWeight <= 1))
        return invalidField("blurRescue.floorWeight", r.floorWeight, "in (0, 1]");
    if (!(std::isfinite(r.minDetailRatio) && r.minDetailRatio >= 0))
        return invalidField("blurRescue.minDetailRatio", r.minDetailRatio, ">= 0");
    if (p.referenceRule != ReferenceRule::kAuto && p.referenceRule != ReferenceRule::kSharpestAll)
        return {StatusCode::kInvalidInput, "referenceRule must be auto or sharpestAll"};
    return {};
}

Status applyParamsJson(const std::string& text, ModeParams* params) {
    try {
        if (params == nullptr) return {StatusCode::kInternal, "applyParamsJson: params is null"};
        const json j = json::parse(text, nullptr, false);
        if (j.is_discarded()) return {StatusCode::kInvalidInput, "not valid JSON"};
        ModeParams merged = *params;   // params is only written when the whole document applies
        applyParams(j, &merged);
        if (Status s = validateModeParams(merged); !s.ok()) return s;
        *params = std::move(merged);
        return {};
    } catch (const ParamError& e) {
        return {StatusCode::kInvalidInput, e.message};
    } catch (const std::bad_alloc&) {
        return {StatusCode::kInternal, "applyParamsJson: out of memory"};
    } catch (const std::exception& e) {
        return {StatusCode::kInternal, std::string("applyParamsJson: ") + e.what()};
    } catch (...) {
        return {StatusCode::kInternal, "applyParamsJson: unknown error"};
    }
}

}  // namespace edgecam
