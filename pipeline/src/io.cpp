#include "edgecam/io.h"

#include <algorithm>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <limits>
#include <new>
#include <numeric>
#include <optional>
#include <utility>

#include <nlohmann/json.hpp>

#include "report.h"
#include "tiff.h"

namespace fs = std::filesystem;
using nlohmann::json;

namespace edgecam {
namespace {

struct ManifestError {
    std::string message;
};

[[noreturn]] void fail(const std::string& msg) { throw ManifestError{msg}; }

const json& need(const json& obj, const char* key, const std::string& where) {
    if (!obj.is_object()) fail(where + " is not an object");
    const auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) fail(where + ": missing \"" + key + "\"");
    return *it;
}

int64_t asInt(const json& v, const std::string& what) {
    if (v.is_number_integer()) return v.get<int64_t>();
    fail(what + " is not an integer");
}

double asNumber(const json& v, const std::string& what) {
    if (v.is_number()) return v.get<double>();
    fail(what + " is not a number");
}

template <size_t N, typename T>
std::array<T, N> asArray(const json& v, const std::string& what) {
    if (!v.is_array() || v.size() != N) fail(what + " must be an array of " + std::to_string(N) + " numbers");
    std::array<T, N> out{};
    for (size_t i = 0; i < N; ++i) out[i] = static_cast<T>(asNumber(v[i], what));
    return out;
}

Cfa parseCfa(const std::string& s) {
    if (s == "RGGB") return Cfa::kRGGB;
    if (s == "GRBG") return Cfa::kGRBG;
    if (s == "GBRG") return Cfa::kGBRG;
    if (s == "BGGR") return Cfa::kBGGR;
    fail("unknown cfa \"" + s + "\"");
}

struct Candidate {
    const json* frame;
    std::string file;
    int64_t timestampNs;
    int manifestIndex;
    FrameRole role;
};

// "bracketRole": "base" | "long"; absent or null means base.
FrameRole parseRole(const json& f, const std::string& where) {
    const auto it = f.find("bracketRole");
    if (it == f.end() || it->is_null()) return FrameRole::kBase;
    if (it->is_string()) {
        if (*it == "base") return FrameRole::kBase;
        if (*it == "long") return FrameRole::kLong;
    }
    fail(where + ".bracketRole must be \"base\" or \"long\", not " + it->dump());
}

// The burst-level fields of burst.json (everything but the frames).
void parseHeader(const json& doc, BurstInput* burst) {
    if (!doc.is_object()) fail("top level is not an object");
    burst->cameraId = need(doc, "cameraId", "burst.json").get<std::string>();
    burst->model = need(doc, "model", "burst.json").get<std::string>();
    burst->buildFingerprint = need(doc, "buildFingerprint", "burst.json").get<std::string>();
    const int64_t w = asInt(need(doc, "width", "burst.json"), "width");
    const int64_t h = asInt(need(doc, "height", "burst.json"), "height");
    if (w < 2 || h < 2 || w > 16384 || h > 16384 || (w & 1) || (h & 1)) fail("width/height out of range or odd");
    burst->width = static_cast<int>(w);
    burst->height = static_cast<int>(h);
    burst->cfa = parseCfa(need(doc, "cfa", "burst.json").get<std::string>());
}

bool flag(const json& f, const char* key, bool dflt) {
    const auto it = f.find(key);
    return it != f.end() && it->is_boolean() ? it->get<bool>() : dflt;
}

FrameMetadata parseFrame(const json& f, const std::string& where) {
    FrameMetadata m;
    m.timestampNs = asInt(need(f, "sensorTimestampNs", where), where + ".sensorTimestampNs");
    m.exposureNs = asInt(need(f, "exposureTimeNs", where), where + ".exposureTimeNs");
    const int64_t iso = asInt(need(f, "iso", where), where + ".iso");
    if (iso < 0 || iso > std::numeric_limits<int>::max()) fail(where + ".iso out of range");
    m.iso = static_cast<int>(iso);
    const char* blackKey = f.contains("dynamicBlackLevel") && !f["dynamicBlackLevel"].is_null() ? "dynamicBlackLevel" : "blackLevel";
    m.blackLevel = asArray<4, float>(need(f, blackKey, where), where + "." + blackKey);
    const char* whiteKey = f.contains("dynamicWhiteLevel") && !f["dynamicWhiteLevel"].is_null() ? "dynamicWhiteLevel" : "whiteLevel";
    const int64_t white = asInt(need(f, whiteKey, where), where + "." + whiteKey);
    if (white <= 0 || white > 65535) fail(where + "." + whiteKey + " out of range");
    m.whiteLevel = static_cast<int>(white);
    if (f.contains("noiseProfile") && !f["noiseProfile"].is_null())
        m.halNoiseProfile = asArray<8, double>(f["noiseProfile"], where + ".noiseProfile");
    m.neutral = asArray<3, float>(need(f, "neutralPoint", where), where + ".neutralPoint");
    if (f.contains("colorTransform") && !f["colorTransform"].is_null())
        m.colorTransform = asArray<9, float>(f["colorTransform"], where + ".colorTransform");
    m.role = parseRole(f, where);
    // M4: "lensAperture" (f-number), optional; null is absent, and so is a value <= 0 (Task 4 review ruling: spec 6.7
    // handles a missing f-number). A value that is not a number is still refused.
    if (const auto it = f.find("lensAperture"); it != f.end() && !it->is_null()) {
        const double a = asNumber(*it, where + ".lensAperture");
        if (std::isfinite(a) && a > 0) m.fNumber = a;
    }
    return m;
}

Status invalid(const std::string& msg) { return {StatusCode::kInvalidInput, msg}; }

Status load(const std::string& folder, int maxFrames, BurstInput* out) {
    if (out == nullptr) return {StatusCode::kInternal, "loadBurstFolder: out is null"};
    if (maxFrames < 1) return invalid("maxFrames must be at least 1");
    const fs::path manifestPath = fs::path(folder) / "burst.json";
    const std::string manifestName = manifestPath.string();

    std::ifstream in(manifestPath, std::ios::binary);
    if (!in) return invalid("cannot open " + manifestName);
    json doc = json::parse(in, nullptr, false);
    if (doc.is_discarded()) return invalid(manifestName + " is not valid JSON");

    BurstInput burst;
    std::vector<FrameMetadata> metas;
    std::vector<std::string> files;
    try {
        parseHeader(doc, &burst);
        const json& frames = need(doc, "frames", "burst.json");
        if (!frames.is_array()) fail("frames is not an array");

        std::vector<Candidate> cands;
        for (size_t i = 0; i < frames.size(); ++i) {
            const json& f = frames[i];
            const std::string where = "frames[" + std::to_string(i) + "]";
            if (!f.is_object()) fail(where + " is not an object");
            if (flag(f, "dropped", false) || !flag(f, "complete", true)) continue;
            const auto file = f.find("file");
            if (file == f.end() || file->is_null()) continue;
            if (!file->is_string()) fail(where + ".file is not a string");
            const std::string name = file->get<std::string>();
            if (name.empty() || name != fs::path(name).filename().string() || name == "." || name == "..")
                fail(where + ".file \"" + name + "\" is not a plain file name");
            cands.push_back({&f, name, asInt(need(f, "sensorTimestampNs", where), where + ".sensorTimestampNs"),
                             static_cast<int>(i), parseRole(f, where)});
        }
        if (cands.empty()) return invalid(manifestName + ": no complete frames");
        std::stable_sort(cands.begin(), cands.end(), [](const Candidate& a, const Candidate& b) { return a.timestampNs < b.timestampNs; });
        // maxFrames counts base frames (the first ones in time); long frames are always kept. Timestamp order stays.
        int bases = 0;
        std::vector<Candidate> kept;
        for (const Candidate& c : cands) {
            if (c.role == FrameRole::kBase && ++bases > maxFrames) continue;
            kept.push_back(c);
        }
        burst.framesAvailable = bases;
        for (const Candidate& c : kept) {
            metas.push_back(parseFrame(*c.frame, "frame " + c.file));
            metas.back().manifestIndex = c.manifestIndex;
            files.push_back(c.file);
        }
    } catch (const ManifestError& e) {
        return invalid(manifestName + ": " + e.message);
    } catch (const json::exception& e) {
        return invalid(manifestName + ": " + e.what());
    }

    // Every header is checked against burst.json; the first one before the frame buffer, whose size comes from the
    // manifest, is allocated, so a manifest that lies about the size is refused without allocating it.
    auto readHeader = [&](size_t i, tiff::DngHeader* header) -> Status {
        const std::string path = (fs::path(folder) / files[i]).string();
        Status s = tiff::readDngHeader(path, header);
        if (!s.ok()) return invalid(path + ": " + s.message);
        if (header->width != burst.width || header->height != burst.height)
            return invalid(path + ": size " + std::to_string(header->width) + "x" + std::to_string(header->height) +
                           " does not match burst.json " + std::to_string(burst.width) + "x" + std::to_string(burst.height));
        if (header->bitsPerSample != 16) return invalid(path + ": not a 16-bit image");
        const auto cfa = tiff::cfaFromPattern(header->cfaPattern);
        if (!cfa || *cfa != burst.cfa) return invalid(path + ": CFA pattern does not match burst.json");
        return {};
    };
    tiff::DngHeader first;
    if (Status s = readHeader(0, &first); !s.ok()) return s;
    const size_t frameSize = static_cast<size_t>(burst.width) * static_cast<size_t>(burst.height);
    burst.pixels.resize(frameSize * files.size());
    for (size_t i = 0; i < files.size(); ++i) {
        const std::string path = (fs::path(folder) / files[i]).string();
        tiff::DngHeader header = first;
        if (i > 0)
            if (Status s = readHeader(i, &header); !s.ok()) return s;
        Status s = tiff::readDngPixels(path, header, burst.pixels.data() + frameSize * i);
        if (!s.ok()) return invalid(path + ": " + s.message);
        if (header.fNumber) metas[i].fNumber = header.fNumber;   // M4: the DNG's FNumber wins over "lensAperture"
        if (i == 0) burst.color = header.color;
    }
    burst.frames = std::move(metas);
    burst.sourceFolder = folder;
    *out = std::move(burst);
    return {};
}

// burstInputFromManifest: every frame complete, not dropped, in ascending timestamp order; no files, no pixels.
Status fromManifest(const std::string& text, const DngColorInfo& color, BurstInput* out) {
    if (out == nullptr) return {StatusCode::kInternal, "burstInputFromManifest: out is null"};
    const json doc = json::parse(text, nullptr, false);
    if (doc.is_discarded()) return invalid("burst.json is not valid JSON");
    BurstInput burst;
    try {
        parseHeader(doc, &burst);
        const json& frames = need(doc, "frames", "burst.json");
        if (!frames.is_array()) fail("frames is not an array");
        if (frames.empty()) fail("no frames");
        int bases = 0;
        for (size_t i = 0; i < frames.size(); ++i) {
            const json& f = frames[i];
            const std::string where = "frames[" + std::to_string(i) + "]";
            if (!f.is_object()) fail(where + " is not an object");
            if (flag(f, "dropped", false)) fail("memory frames must not be dropped (frame " + std::to_string(i) + ")");
            if (!flag(f, "complete", true)) fail("memory frames must be complete (frame " + std::to_string(i) + ")");
            FrameMetadata m = parseFrame(f, where);
            m.manifestIndex = static_cast<int>(i);
            if (!burst.frames.empty() && m.timestampNs <= burst.frames.back().timestampNs)
                fail("frames not in timestamp order (frame " + std::to_string(i) + ")");
            bases += m.role == FrameRole::kBase ? 1 : 0;
            burst.frames.push_back(m);
        }
        burst.framesAvailable = bases;
    } catch (const ManifestError& e) {
        return invalid("burst.json: " + e.message);
    } catch (const json::exception& e) {
        return invalid(std::string("burst.json: ") + e.what());
    }
    burst.color = color;
    *out = std::move(burst);
    return {};
}

// DngColorInfo as JSON: every key present; matrices are 9 numbers or null.
const char* const kMatrixKeys[4] = {"colorMatrix1", "colorMatrix2", "forwardMatrix1", "forwardMatrix2"};

std::array<int, 2> asIntPair(const json& v, const std::string& what) {
    if (!v.is_array() || v.size() != 2) fail(what + " must be an array of 2 integers");
    std::array<int, 2> out{};
    for (size_t i = 0; i < 2; ++i) {
        const int64_t x = asInt(v[i], what);
        if (x < 0 || x > std::numeric_limits<int>::max()) fail(what + " out of range");
        out[i] = static_cast<int>(x);
    }
    return out;
}

Status colorFromJson(const std::string& text, DngColorInfo* out) {
    if (out == nullptr) return {StatusCode::kInternal, "dngColorInfoFromJson: out is null"};
    const json doc = json::parse(text, nullptr, false);
    if (doc.is_discarded()) return invalid("colour info is not valid JSON");
    DngColorInfo c;
    try {
        if (!doc.is_object()) fail("not an object");
        auto key = [&](const char* k) -> const json& {
            const auto it = doc.find(k);
            if (it == doc.end()) fail(std::string("missing \"") + k + "\"");
            return *it;
        };
        std::optional<std::array<double, 9>>* matrices[4] = {&c.colorMatrix1, &c.colorMatrix2, &c.forwardMatrix1, &c.forwardMatrix2};
        for (int i = 0; i < 4; ++i) {
            const json& v = key(kMatrixKeys[i]);
            if (!v.is_null()) *matrices[i] = asArray<9, double>(v, kMatrixKeys[i]);
        }
        for (const auto& [k, dst] : {std::pair<const char*, int*>{"calibrationIlluminant1", &c.calibrationIlluminant1},
                                     {"calibrationIlluminant2", &c.calibrationIlluminant2}}) {
            const int64_t v = asInt(key(k), k);
            if (v < 0 || v > 65535) fail(std::string(k) + " out of range");
            *dst = static_cast<int>(v);
        }
        c.defaultCropOrigin = asIntPair(key("defaultCropOrigin"), "defaultCropOrigin");
        c.defaultCropSize = asIntPair(key("defaultCropSize"), "defaultCropSize");
        for (const auto& [k, dst] : {std::pair<const char*, std::string*>{"make", &c.make}, {"model", &c.model},
                                     {"uniqueCameraModel", &c.uniqueCameraModel}}) {
            const json& v = key(k);
            if (!v.is_string()) fail(std::string(k) + " is not a string");
            *dst = v.get<std::string>();
        }
    } catch (const ManifestError& e) {
        return invalid("colour info: " + e.message);
    } catch (const json::exception& e) {
        return invalid(std::string("colour info: ") + e.what());
    }
    *out = std::move(c);
    return {};
}

}  // namespace

Status burstInputFromManifest(const std::string& burstJson, const DngColorInfo& color, BurstInput* out) {
    try {
        return fromManifest(burstJson, color, out);
    } catch (const std::bad_alloc&) {
        return {StatusCode::kInternal, "burstInputFromManifest: out of memory"};
    } catch (const std::exception& e) {
        return {StatusCode::kInternal, std::string("burstInputFromManifest: ") + e.what()};
    } catch (...) {
        return {StatusCode::kInternal, "burstInputFromManifest: unknown error"};
    }
}

Status dngColorInfoFromJson(const std::string& text, DngColorInfo* out) {
    try {
        return colorFromJson(text, out);
    } catch (const std::bad_alloc&) {
        return {StatusCode::kInternal, "dngColorInfoFromJson: out of memory"};
    } catch (const std::exception& e) {
        return {StatusCode::kInternal, std::string("dngColorInfoFromJson: ") + e.what()};
    } catch (...) {
        return {StatusCode::kInternal, "dngColorInfoFromJson: unknown error"};
    }
}

std::string dngColorInfoToJson(const DngColorInfo& c) {
    try {
        json j = json::object();
        const std::optional<std::array<double, 9>>* matrices[4] = {&c.colorMatrix1, &c.colorMatrix2, &c.forwardMatrix1, &c.forwardMatrix2};
        for (int i = 0; i < 4; ++i) j[kMatrixKeys[i]] = *matrices[i] ? json(**matrices[i]) : json(nullptr);
        j["calibrationIlluminant1"] = c.calibrationIlluminant1;
        j["calibrationIlluminant2"] = c.calibrationIlluminant2;
        j["defaultCropOrigin"] = c.defaultCropOrigin;
        j["defaultCropSize"] = c.defaultCropSize;
        j["make"] = c.make;
        j["model"] = c.model;
        j["uniqueCameraModel"] = c.uniqueCameraModel;
        // Doubles are written to round-trip exactly; invalid UTF-8 is replaced rather than thrown on.
        return j.dump(-1, ' ', false, json::error_handler_t::replace);
    } catch (...) {
        return {};
    }
}

Status loadBurstFolder(const std::string& folder, int maxFrames, BurstInput* out) {
    try {
        return load(folder, maxFrames, out);
    } catch (const std::bad_alloc&) {
        return {StatusCode::kInternal, "out of memory loading " + folder};
    } catch (const std::exception& e) {
        return {StatusCode::kInternal, std::string("loadBurstFolder: ") + e.what()};
    } catch (...) {
        return {StatusCode::kInternal, "loadBurstFolder: unknown error"};
    }
}

Status writeLinearDng(const std::string& path, const BurstInput& burstMetadata, const FrameMetadata& reference,
                      const LinearOutput& linear) {
    try {
        const std::string where = "writeLinearDng " + path + ": ";
        if (linear.width <= 0 || linear.height <= 0 || linear.pixels.size() != size_t(linear.width) * size_t(linear.height))
            return {StatusCode::kInvalidInput, where + "linear output of " + std::to_string(linear.pixels.size()) +
                                                   " pixels is not " + std::to_string(linear.width) + "x" +
                                                   std::to_string(linear.height)};
        tiff::DngWriteSpec spec;
        spec.width = linear.width;
        spec.height = linear.height;
        spec.cfa = burstMetadata.cfa;
        spec.pixels = linear.pixels.data();
        spec.blackLevel = {0, 0, 0, 0};   // the data is DN above black (spec 6.7), scaled to 0..65535
        spec.whiteLevel = 65535;
        spec.asShotNeutral = reference.neutral;
        spec.color = burstMetadata.color;
        spec.exposureSeconds = double(reference.exposureNs) * 1e-9;
        spec.iso = reference.iso;
        spec.software = std::string("EdgeCam pipeline ") + kPipelineVersion;
        if (linear.appliedShading) {
            const ShadingCalibration& sh = *linear.appliedShading;
            const int gw = sh.gridWidth, gh = sh.gridHeight;
            if (gw < 2 || gh < 2 || sh.gains.size() != size_t(gw) * size_t(gh) * 4)
                return {StatusCode::kInvalidInput, where + "applied shading has no valid " + std::to_string(gw) + "x" +
                                                       std::to_string(gh) + " gain grid"};
            // One GainMap per CFA position (row p / 2, column p % 2), on the calibration's corner-aligned grid.
            for (int p = 0; p < 4; ++p) {
                tiff::GainMapPlane plane;
                plane.top = p / 2;
                plane.left = p % 2;
                plane.pointsV = gh;
                plane.pointsH = gw;
                plane.gains.resize(size_t(gw) * size_t(gh));
                for (size_t i = 0; i < plane.gains.size(); ++i) plane.gains[i] = sh.gains[i * 4 + size_t(p)];
                spec.gainMaps.push_back(std::move(plane));
            }
        }
        Status s = tiff::writeDng(path, spec);
        if (!s.ok()) return {s.code, where + s.message};   // kInternal when the file cannot be written
        return {};
    } catch (const std::bad_alloc&) {
        return {StatusCode::kInternal, "writeLinearDng: out of memory"};
    } catch (const std::exception& e) {
        return {StatusCode::kInternal, std::string("writeLinearDng: ") + e.what()};
    } catch (...) {
        return {StatusCode::kInternal, "writeLinearDng: unknown error"};
    }
}

}  // namespace edgecam
