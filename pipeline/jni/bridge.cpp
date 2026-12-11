// The JNI-free bridge (M3 spec 5.2). See bridge.h.
#include "bridge.h"

#include <chrono>
#include <cstring>
#include <exception>
#include <new>
#include <optional>
#include <string>
#include <utility>
#include <vector>

#include <nlohmann/json.hpp>

#include "edgecam/calibration.h"
#include "edgecam/io.h"
#include "edgecam/output.h"
#include "edgecam/params.h"
#include "edgecam/pipeline.h"
#include "report.h"

namespace edgecam::bridge {

namespace {

using Clock = std::chrono::steady_clock;
using nlohmann::json;

double msSince(Clock::time_point t0) { return std::chrono::duration<double, std::milli>(Clock::now() - t0).count(); }

Status invalid(std::string message) { return {StatusCode::kInvalidInput, std::move(message)}; }

// kInternal without letting a second allocation failure escape.
void setInternal(Status& status, const char* message) noexcept {
    status.code = StatusCode::kInternal;
    try {
        status.message = message;
    } catch (...) {
        status.message.clear();
    }
}

const char* cfaName(Cfa cfa) {
    switch (cfa) {
        case Cfa::kRGGB: return "RGGB";
        case Cfa::kGRBG: return "GRBG";
        case Cfa::kGBRG: return "GBRG";
        case Cfa::kBGGR: return "BGGR";
    }
    return "RGGB";
}

// The burst without its pixels (no pixel copy): moved out, copied, moved back; restored if the copy throws.
BurstInput metadataOf(BurstInput& burst) {
    std::vector<uint16_t> pixels = std::move(burst.pixels);
    burst.pixels.clear();
    BurstInput meta;
    try {
        meta = burst;
    } catch (...) {
        burst.pixels = std::move(pixels);
        throw;
    }
    burst.pixels = std::move(pixels);
    return meta;
}

Status prepareMemory(const std::string& manifestJson, const std::string& colorJson,
                     const std::vector<const uint8_t*>& frames, const std::vector<size_t>& frameBytes, int64_t shutterNs,
                     BurstInput* out) {
    DngColorInfo color;
    if (Status s = dngColorInfoFromJson(colorJson, &color); !s.ok()) return s;
    BurstInput in;
    if (Status s = burstInputFromManifest(manifestJson, color, &in); !s.ok()) return s;
    if (frames.size() != in.frames.size())
        return invalid(std::to_string(frames.size()) + " frames given, the manifest has " + std::to_string(in.frames.size()));
    if (frameBytes.size() != frames.size())
        return invalid(std::to_string(frameBytes.size()) + " frame sizes for " + std::to_string(frames.size()) + " frames");
    const size_t pixelsPerFrame = size_t(in.width) * size_t(in.height);
    const size_t expected = pixelsPerFrame * sizeof(uint16_t);
    for (size_t i = 0; i < frames.size(); ++i) {
        if (frameBytes[i] != expected)
            return invalid("frame size " + std::to_string(frameBytes[i]) + " bytes, expected " + std::to_string(expected) +
                           " (frame " + std::to_string(i) + ")");
        if (frames[i] == nullptr) return invalid("frame " + std::to_string(i) + " has no data");
    }
    // The one copy of D11: afterwards the caller's buffers may be reused at once.
    in.pixels.resize(pixelsPerFrame * frames.size());
    for (size_t i = 0; i < frames.size(); ++i) std::memcpy(in.pixels.data() + i * pixelsPerFrame, frames[i], expected);
    in.shutterTimestampNs = shutterNs;
    *out = std::move(in);
    return {};
}

// Wraps a prepare: times it, converts exceptions, and stores the burst on success.
template <typename F>
std::unique_ptr<Job> prepareJob(F&& load) noexcept {
    std::unique_ptr<Job> job(new (std::nothrow) Job);
    if (!job) return nullptr;
    const Clock::time_point t0 = Clock::now();
    try {
        BurstInput in;
        job->status = load(&in);
        if (job->status.ok()) {
            job->burst = std::move(in);
            job->prepared = true;
        }
    } catch (const std::bad_alloc&) {
        setInternal(job->status, "out of memory");
    } catch (...) {
        setInternal(job->status, "internal error");
    }
    if (!job->status.ok()) job->burst = BurstInput{};
    job->prepareMs = msSince(t0);
    return job;
}

void clearOutputs(Job& job) noexcept {
    job.output = PipelineOutput{};
    job.rgba = RgbaImage{};
    job.gainMap = GainMapOutput{};
    job.hasGainMap = false;
    job.reportJson.clear();
    job.referenceManifestIndex = -1;
    job.pipelineMs = 0;
    job.rotateMs = 0;
}

void runJob(Job& job, const std::string& calibrationDir, const std::string& paramsJson, int rotationDegrees) {
    if (rotationDegrees != 0 && rotationDegrees != 90 && rotationDegrees != 180 && rotationDegrees != 270) {
        job.status = invalid("rotation " + std::to_string(rotationDegrees) + " must be 0, 90, 180 or 270");
        return;
    }
    ModeParams params;
    if (Status s = applyParamsJson(paramsJson.empty() ? std::string("{}") : paramsJson, &params); !s.ok()) {
        job.status = s;
        return;
    }
    std::optional<Calibration> calibration;
    if (!calibrationDir.empty()) {
        CalibrationLoad load = loadCalibration(calibrationDir);
        if (load.error != CalibrationError::kNone || !load.calibration) {
            // The prefix lets the runner tell a calibration it should drop (D19) from other refusals (ruling P15).
            job.status = {load.error == CalibrationError::kUnsupportedSchema ? StatusCode::kUnsupportedCalibrationSchema
                                                                             : StatusCode::kInvalidInput,
                          "calibration: " + load.message};
            return;
        }
        calibration = std::move(load.calibration);
    }
    const Calibration* cal = calibration ? &*calibration : nullptr;

    // Ruling P1: every refusal before runPipeline consumes the burst, so a refused job keeps it and can run again.
    std::string report;
    if (Status s = checkPipelineInput(job.burst, cal, params, &report); !s.ok()) {
        job.status = s;
        job.reportJson = std::move(report);
        return;
    }

    BurstInput meta = metadataOf(job.burst);
    const Clock::time_point t0 = Clock::now();
    PipelineOutput po = runPipeline(std::move(job.burst), cal, params);
    job.consumed = true;
    job.burst = BurstInput{};
    job.pipelineMs = msSince(t0);
    job.metadata = std::move(meta);
    job.status = po.status;
    job.reportJson = std::move(po.reportJson);
    if (!po.status.ok()) return;

    const json rep = json::parse(job.reportJson, nullptr, false);
    if (rep.is_object() && rep.contains("referenceIndex") && rep["referenceIndex"].is_number_integer())
        job.referenceManifestIndex = rep["referenceIndex"].get<int>();

    const Clock::time_point t1 = Clock::now();
    if (po.finished) {
        job.rgba = toRotatedRgba(*po.finished, rotationDegrees);
        po.finished.reset();   // only the rotated image is kept
        if (job.rgba.width == 0) {
            job.status = {StatusCode::kInternal, "finished image could not be rotated"};
            return;
        }
    }
    if (po.gainMap) {
        job.gainMap = rotateGainMap(*po.gainMap, rotationDegrees);
        po.gainMap.reset();
        if (job.gainMap.width == 0) {
            job.status = {StatusCode::kInternal, "gain map could not be rotated"};
            return;
        }
        job.hasGainMap = true;
    }
    job.rotateMs = msSince(t1);
    job.output = std::move(po);   // keeps the linear image for writeLinearDng
}

bool copyRows(const uint8_t* src, int width, int height, int bytesPerPixel, uint8_t* dst, size_t capacity, int rowBytes) {
    if (src == nullptr || dst == nullptr || width <= 0 || height <= 0) return false;
    const size_t row = size_t(width) * size_t(bytesPerPixel);
    if (rowBytes < 0 || size_t(rowBytes) < row) return false;
    const size_t needed = size_t(rowBytes) * size_t(height - 1) + row;
    if (capacity < needed) return false;
    for (int y = 0; y < height; ++y) std::memcpy(dst + size_t(y) * size_t(rowBytes), src + size_t(y) * row, row);
    return true;
}

}  // namespace

std::string version() {
    try {
        return std::string("EdgeCam pipeline ") + kPipelineVersion;
    } catch (...) {
        return std::string();
    }
}

std::unique_ptr<Job> prepareFromMemory(const std::string& manifestJson, const std::string& colorJson,
                                       const std::vector<const uint8_t*>& frames, size_t frameBytes, int64_t shutterNs) {
    return prepareJob([&](BurstInput* out) {
        const std::vector<size_t> sizes(frames.size(), frameBytes);
        return prepareMemory(manifestJson, colorJson, frames, sizes, shutterNs, out);
    });
}

std::unique_ptr<Job> prepareFromMemory(const std::string& manifestJson, const std::string& colorJson,
                                       const std::vector<const uint8_t*>& frames, const std::vector<size_t>& frameBytes,
                                       int64_t shutterNs) {
    return prepareJob([&](BurstInput* out) {
        return prepareMemory(manifestJson, colorJson, frames, frameBytes, shutterNs, out);
    });
}

std::unique_ptr<Job> prepareFromFolder(const std::string& folder, int64_t shutterNs) {
    return prepareJob([&](BurstInput* out) {
        Status s = loadBurstFolder(folder, 64, out);
        if (s.ok()) out->shutterTimestampNs = shutterNs;
        return s;
    });
}

void run(Job& job, const std::string& calibrationDir, const std::string& paramsJson, int rotationDegrees) {
    if (!job.prepared || job.consumed) return;
    clearOutputs(job);
    job.status = Status{};
    job.rotationDegrees = rotationDegrees;
    try {
        runJob(job, calibrationDir, paramsJson, rotationDegrees);
    } catch (const std::bad_alloc&) {
        setInternal(job.status, "out of memory");
    } catch (...) {
        setInternal(job.status, "internal error");
    }
    if (!job.status.ok()) {
        // A failure keeps the report (and, before consumption, the burst) but no image.
        job.output.linear.reset();
        job.output.finished.reset();
        job.output.gainMap.reset();
        job.rgba = RgbaImage{};
        job.gainMap = GainMapOutput{};
        job.hasGainMap = false;
    }
}

std::string resultJson(const Job& job) {
    try {
        json r;
        r["status"] = {{"code", statusCodeName(job.status.code)}, {"message", job.status.message}};
        r["finished"] = job.rgba.width > 0 ? json{{"width", job.rgba.width}, {"height", job.rgba.height}} : json(nullptr);
        if (job.hasGainMap) {
            const GainMapOutput& g = job.gainMap;
            r["gainMap"] = {{"width", g.width},        {"height", g.height},         {"ratioMin", g.ratioMin},
                            {"ratioMax", g.ratioMax},  {"gamma", g.gamma},           {"epsilonSdr", g.epsilonSdr},
                            {"epsilonHdr", g.epsilonHdr}};
        } else {
            r["gainMap"] = nullptr;
        }
        r["linearAvailable"] = job.output.linear.has_value();
        r["rotationDegrees"] = job.rotationDegrees;
        r["timingsMs"] = {{"prepare", job.prepareMs}, {"pipeline", job.pipelineMs}, {"rotate", job.rotateMs}};
        json rep = job.reportJson.empty() ? json(nullptr) : json::parse(job.reportJson, nullptr, false);
        r["report"] = rep.is_discarded() ? json(nullptr) : std::move(rep);
        return r.dump();
    } catch (...) {
        try {
            return "{\"status\": {\"code\": \"internal\", \"message\": \"out of memory\"}, \"finished\": null, "
                   "\"gainMap\": null, \"linearAvailable\": false, \"rotationDegrees\": 0, "
                   "\"timingsMs\": {\"prepare\": 0, \"pipeline\": 0, \"rotate\": 0}, \"report\": null}";
        } catch (...) {
            return std::string();
        }
    }
}

std::string inputSummaryJson(const Job& job) {
    try {
        json r;
        if (!job.prepared) {
            r = {{"frames", 0}, {"longFrames", 0}, {"width", 0}, {"height", 0}, {"cfa", nullptr}, {"color", nullptr}};
            return r.dump();
        }
        const BurstInput& b = job.consumed ? job.metadata : job.burst;
        int longFrames = 0;
        for (const FrameMetadata& m : b.frames) longFrames += m.role == FrameRole::kLong ? 1 : 0;
        json color = json::parse(dngColorInfoToJson(b.color), nullptr, false);
        r = {{"frames", b.frames.size()}, {"longFrames", longFrames}, {"width", b.width}, {"height", b.height},
             {"cfa", cfaName(b.cfa)}, {"color", color.is_discarded() ? json(nullptr) : std::move(color)}};
        return r.dump();
    } catch (...) {
        return std::string();
    }
}

bool copyRgba(const Job& job, uint8_t* dst, size_t capacity, int rowBytes) {
    if (job.rgba.rgba.size() != size_t(job.rgba.width) * size_t(job.rgba.height) * 4) return false;
    return copyRows(job.rgba.rgba.data(), job.rgba.width, job.rgba.height, 4, dst, capacity, rowBytes);
}

bool copyGainMap(const Job& job, uint8_t* dst, size_t capacity, int rowBytes) {
    if (!job.hasGainMap || job.gainMap.values.size() != size_t(job.gainMap.width) * size_t(job.gainMap.height)) return false;
    return copyRows(job.gainMap.values.data(), job.gainMap.width, job.gainMap.height, 1, dst, capacity, rowBytes);
}

std::string writeLinearDng(const Job& job, const std::string& path) {
    try {
        if (!job.output.linear) return "no linear image: the job has not run successfully with produceLinear";
        const FrameMetadata* ref = nullptr;
        for (size_t n = 0; n < job.metadata.frames.size() && ref == nullptr; ++n) {
            const FrameMetadata& f = job.metadata.frames[n];
            // runPipeline names a frame without a manifestIndex by its position.
            if ((f.manifestIndex >= 0 ? f.manifestIndex : int(n)) == job.referenceManifestIndex) ref = &f;
        }
        if (ref == nullptr) return "reference frame " + std::to_string(job.referenceManifestIndex) + " not found";
        const Status s = edgecam::writeLinearDng(path, job.metadata, *ref, *job.output.linear);
        if (s.ok()) return std::string();
        return s.message.empty() ? std::string("linear DNG could not be written") : s.message;
    } catch (const std::bad_alloc&) {
        return "out of memory";
    } catch (...) {
        return "internal error";
    }
}

}  // namespace edgecam::bridge
