// pipeline-cli (M2 spec section 9): runs the merge pipeline on a burst folder.
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <functional>
#include <fstream>
#include <iostream>
#include <optional>
#include <sstream>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "edgecam/calibration.h"
#include "edgecam/io.h"
#include "edgecam/pipeline.h"

namespace fs = std::filesystem;
using nlohmann::json;
using namespace edgecam;

namespace {

constexpr int kExitUsage = 2, kExitInvalid = 3, kExitCalibration = 4, kExitBudget = 5, kExitOther = 1;

const char* kUsage =
    "usage: pipeline-cli <burst folder> --out <dir> (--calibration <camera folder> | --no-calibration)\n"
    "                    [--max-frames N] [--no-dng] [--no-finish] [--jpeg-quality Q] [--params <json file | {json}>]\n";

struct UsageError {
    std::string message;
};

// ---- --params: merge a JSON object into ModeParams by field name; unknown fields and wrong types are usage errors. ----

[[noreturn]] void bad(const std::string& path, const std::string& what) { throw UsageError{"--params: " + path + ": " + what}; }

std::string join(const std::string& prefix, const std::string& key) { return prefix.empty() ? key : prefix + "." + key; }

template <class T>
void setNumber(const json& v, const std::string& path, T* dst) {
    if (!v.is_number()) bad(path, "expected a number");
    const double d = v.get<double>();
    if (!std::isfinite(d)) bad(path, "expected a finite number");
    if constexpr (std::is_integral_v<T>) {
        if (!v.is_number_integer() || d < 0 || d > 9.0e15) bad(path, "expected a non-negative integer");
        *dst = static_cast<T>(v.get<int64_t>());
    } else {
        *dst = static_cast<T>(d);
    }
}

void setBool(const json& v, const std::string& path, bool* dst) {
    if (!v.is_boolean()) bad(path, "expected true or false");
    *dst = v.get<bool>();
}

void applyObject(const json& obj, const std::string& prefix, const std::string& what,
                 const std::vector<std::pair<std::string, std::function<void(const json&, const std::string&)>>>& fields) {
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
        if (!found) bad(join(prefix, it.key()), "unknown field");
    }
}

void applyParams(const json& j, ModeParams* p) {
    using F = std::function<void(const json&, const std::string&)>;
    auto num = [](auto* dst) -> F { return [dst](const json& v, const std::string& path) { setNumber(v, path, dst); }; };
    auto flag = [](bool* dst) -> F { return [dst](const json& v, const std::string& path) { setBool(v, path, dst); }; };
    applyObject(j, "", "ModeParams",
                {{"maxFrames", num(&p->maxFrames)},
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
                 {"finish", [p, num](const json& v, const std::string& path) {
                      applyObject(v, path, "FinishParams",
                                  {{"brightness", [p](const json& b, const std::string& bp) {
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
                  }}});
}

json parseParams(const std::string& arg) {
    std::string text;
    if (!arg.empty() && arg[0] == '{') {
        text = arg;
    } else {
        std::ifstream f(arg, std::ios::binary);
        if (!f) throw UsageError{"--params: cannot read " + arg};
        std::stringstream ss;
        ss << f.rdbuf();
        text = ss.str();
    }
    json j = json::parse(text, nullptr, false);
    if (j.is_discarded()) throw UsageError{"--params: not valid JSON"};
    return j;
}

// ---- helpers ----

int exitCodeFor(StatusCode c) {
    switch (c) {
        case StatusCode::kOk: return 0;
        case StatusCode::kInvalidInput: return kExitInvalid;
        case StatusCode::kUnsupportedCalibrationSchema:
        case StatusCode::kCalibrationMismatch: return kExitCalibration;
        case StatusCode::kBudgetExceeded: return kExitBudget;
        default: return kExitOther;
    }
}

// report.json error.code of a calibration the loader refused (exit 4), naming the real cause. Same spelling as the
// library's codes (statusCodeName): lowerCamel, no k prefix.
const char* calibrationCodeName(CalibrationError e) {
    switch (e) {
        case CalibrationError::kUnsupportedSchema: return "unsupportedCalibrationSchema";
        case CalibrationError::kNotFound:
        case CalibrationError::kMissingFile: return "calibrationMissing";
        case CalibrationError::kMalformed:
        case CalibrationError::kBadBinary:
        case CalibrationError::kNone: break;
    }
    return "calibrationCorrupt";
}

bool writeText(const fs::path& p, const std::string& s) {
    std::ofstream f(p, std::ios::binary);
    f << s;
    return bool(f);
}

// A report for failures that happen before runPipeline (loader errors): only the error and the load time.
std::string earlyReport(const std::string& code, const std::string& message, double loadMs) {
    json r;
    r["error"] = {{"code", code}, {"message", message}};
    r["timingsMs"] = {{"load", loadMs}};
    return r.dump(2) + "\n";
}

int fail(const fs::path& outDir, const std::string& code, const std::string& message, double loadMs, int exitCode) {
    std::cerr << "pipeline-cli: " << message << "\n";
    std::error_code ec;
    if (fs::exists(outDir, ec)) writeText(outDir / "report.json", earlyReport(code, message, loadMs));
    return exitCode;
}

int run(int argc, char** argv) {
    std::string folder, outDir, calDir, paramsArg;
    bool noCal = false, noDng = false, noFinish = false;
    std::optional<int> maxFrames;
    int jpegQuality = 95;   // spec 6.7
    auto needValue = [&](int& i, const std::string& opt) -> std::string {
        if (i + 1 >= argc) throw UsageError{opt + " needs a value"};
        return argv[++i];
    };
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        if (a == "--out") outDir = needValue(i, a);
        else if (a == "--calibration") calDir = needValue(i, a);
        else if (a == "--no-calibration") noCal = true;
        else if (a == "--no-dng") noDng = true;
        else if (a == "--no-finish") noFinish = true;
        else if (a == "--params") paramsArg = needValue(i, a);
        else if (a == "--max-frames" || a == "--jpeg-quality") {
            const std::string v = needValue(i, a);
            char* end = nullptr;
            const long n = std::strtol(v.c_str(), &end, 10);
            if (v.empty() || *end != '\0' || n < 1 || n > 100000) throw UsageError{a + " needs a positive integer"};
            if (a == "--max-frames") maxFrames = int(n);
            else {
                if (n > 100) throw UsageError{"--jpeg-quality must be 1 to 100"};
                jpegQuality = int(n);
            }
        } else if (a.rfind("--", 0) == 0) throw UsageError{"unknown option " + a};
        else if (folder.empty()) folder = a;
        else throw UsageError{"unexpected argument " + a};
    }
    if (folder.empty() || outDir.empty()) throw UsageError{"a burst folder and --out are required"};
    if (!noCal && calDir.empty()) throw UsageError{"choose --calibration DIR or --no-calibration"};
    if (noCal && !calDir.empty()) throw UsageError{"--calibration and --no-calibration are exclusive"};

    ModeParams params;
    if (!paramsArg.empty()) applyParams(parseParams(paramsArg), &params);
    if (maxFrames) params.maxFrames = *maxFrames;
    if (noDng) params.produceLinear = false;
    if (noFinish) params.produceFinished = false;

    const fs::path out(outDir);
    std::error_code ec;
    fs::create_directories(out, ec);
    if (ec) {
        std::cerr << "pipeline-cli: cannot create " << outDir << ": " << ec.message() << "\n";
        return kExitOther;
    }

    std::optional<Calibration> calibration;
    if (!noCal) {
        CalibrationLoad cl = loadCalibration(calDir);
        if (cl.error != CalibrationError::kNone || !cl.calibration)
            return fail(out, calibrationCodeName(cl.error), cl.message, 0, kExitCalibration);
        calibration = std::move(cl.calibration);
    }

    using Clock = std::chrono::steady_clock;
    const Clock::time_point t0 = Clock::now();
    BurstInput burst;
    const Status ls = loadBurstFolder(folder, params.maxFrames, &burst);
    const double loadMs = std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
    if (!ls.ok()) return fail(out, statusCodeName(ls.code), ls.message, loadMs, exitCodeFor(ls.code) == 0 ? kExitInvalid : exitCodeFor(ls.code));

    // runPipeline consumes the burst; keep its metadata (no pixels) for the DNG writer.
    std::vector<uint16_t> pixels = std::move(burst.pixels);
    BurstInput meta = burst;   // metadata only: no pixel copy
    burst.pixels = std::move(pixels);

    PipelineOutput po = runPipeline(std::move(burst), calibration ? &*calibration : nullptr, params);

    json rep = json::parse(po.reportJson, nullptr, false);
    if (!rep.is_discarded() && rep.is_object()) {
        if (!rep.contains("timingsMs") || !rep["timingsMs"].is_object()) rep["timingsMs"] = json::object();
        rep["timingsMs"]["load"] = loadMs;
        writeText(out / "report.json", rep.dump(2) + "\n");
    } else {
        writeText(out / "report.json", po.reportJson);
    }
    if (!po.status.ok()) {
        std::cerr << "pipeline-cli: " << po.status.message << "\n";
        return exitCodeFor(po.status.code);
    }

    Status ws;
    if (po.linear) {
        int refManifest = rep.is_object() && rep.contains("referenceIndex") ? rep["referenceIndex"].get<int>() : -1;
        const FrameMetadata* ref = nullptr;
        for (const auto& f : meta.frames)
            if (f.manifestIndex == refManifest) ref = &f;
        if (ref == nullptr && !meta.frames.empty()) ref = &meta.frames.front();
        if (ref != nullptr) ws = writeLinearDng((out / "merged.dng").string(), meta, *ref, *po.linear);
    }
    if (ws.ok() && po.finished) ws = writePng((out / "final.png").string(), *po.finished);
    if (ws.ok() && po.finished) ws = writeJpeg((out / "final.jpg").string(), *po.finished, jpegQuality);
    if (!ws.ok()) {
        // Spec 9: an output that cannot be written is "anything else" (exit 1), whatever the writer's code; the report
        // written above gains the error. Outputs written before the failure are left in place.
        std::cerr << "pipeline-cli: " << ws.message << "\n";
        if (!rep.is_discarded() && rep.is_object()) {
            rep["error"] = {{"code", statusCodeName(ws.code == StatusCode::kOk ? StatusCode::kInternal : ws.code)}, {"message", ws.message}};
            writeText(out / "report.json", rep.dump(2) + "\n");
        }
        return kExitOther;
    }
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    try {
        return run(argc, argv);
    } catch (const UsageError& e) {
        std::cerr << "pipeline-cli: " << e.message << "\n" << kUsage;
        return kExitUsage;
    } catch (const std::exception& e) {
        std::cerr << "pipeline-cli: internal error: " << e.what() << "\n";
        return kExitOther;
    }
}
