#include "edgecam/calibration.h"

#include <nlohmann/json.hpp>

#include <cmath>
#include <cstring>
#include <exception>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <limits>

namespace edgecam {
namespace {

namespace fs = std::filesystem;
using json = nlohmann::json;

constexpr const char* kJsonFile = "calibration.json";
const char* const kCfaPatterns[] = {"RGGB", "GRBG", "GBRG", "BGGR"};
const char* const kStatuses[] = {"measured", "skipped", "inconclusive"};
const char* const kVerdicts[] = {"works", "does_not_work", "inconclusive"};
const char* const kFitQualities[] = {"good", "fair", "poor"};

template <size_t N>
bool oneOf(const std::string& v, const char* const (&options)[N]) {
    for (const char* o : options) {
        if (v == o) return true;
    }
    return false;
}

template <size_t N>
std::string joined(const char* const (&options)[N]) {
    std::string s;
    for (size_t i = 0; i < N; ++i) s += (i ? ", " : "") + std::string(options[i]);
    return s;
}

// ---------------------------------------------------------------- value checks

bool toInt64(const json& v, int64_t& out) {
    if (v.is_number_unsigned()) {
        const auto u = v.get<uint64_t>();
        if (u > static_cast<uint64_t>(std::numeric_limits<int64_t>::max())) return false;
        out = static_cast<int64_t>(u);
        return true;
    }
    if (v.is_number_integer()) {
        out = v.get<int64_t>();
        return true;
    }
    return false;
}

/** Spec 6.2: a `file` value names a file in the camera folder: no separator, not absolute, not . or .. */
bool isBareFileName(const std::string& name) {
    return !name.empty() && name != "." && name != ".." && name.find('/') == std::string::npos &&
           name.find('\\') == std::string::npos && !fs::path(name).is_absolute();
}

bool toInt(const json& v, int& out) {
    int64_t w = 0;
    if (!toInt64(v, w) || w < std::numeric_limits<int>::min() || w > std::numeric_limits<int>::max()) return false;
    out = static_cast<int>(w);
    return true;
}

/** Any finite JSON number, integers included (number[] fields may hold ints). */
bool toNum(const json& v, double& out) {
    if (!v.is_number()) return false;
    const double d = v.get<double>();
    if (!std::isfinite(d)) return false;
    out = d;
    return true;
}

template <size_t N>
bool toNums(const json& v, std::array<double, N>& out) {
    if (!v.is_array() || v.size() != N) return false;
    std::array<double, N> tmp{};
    for (size_t i = 0; i < N; ++i) {
        if (!toNum(v[i], tmp[i])) return false;
    }
    out = tmp;
    return true;
}

// ---------------------------------------------------------------- JSON reader

/** Reads keys from the document, recording one problem per bad key (spec 6.2 rules). */
class Reader {
public:
    std::vector<std::string> probs;

    /** The object under key, or an empty object (its keys then report as missing). */
    const json& obj(const json& parent, const std::string& key, const std::string& path) {
        const json* v = find(parent, key);
        if (v != nullptr && v->is_object()) return *v;
        if (v != nullptr) probs.push_back(path + " must be an object");
        return emptyObject();
    }

    /** A required array, or nullptr (problem recorded). */
    const json* arr(const json& parent, const std::string& key, const std::string& path) {
        const json* v = req(parent, key, path);
        if (v == nullptr) return nullptr;
        if (!v->is_array()) {
            probs.push_back(path + " must be a list");
            return nullptr;
        }
        return v;
    }

    std::string str(const json& parent, const std::string& key, const std::string& path) {
        const json* v = req(parent, key, path);
        if (v == nullptr) return {};
        if (!v->is_string()) {
            probs.push_back(path + " must be a string");
            return {};
        }
        return v->get<std::string>();
    }

    template <size_t N>
    std::string choice(const json& parent, const std::string& key, const std::string& path,
                       const char* const (&options)[N]) {
        const size_t before = probs.size();
        std::string s = str(parent, key, path);
        if (probs.size() == before && !oneOf(s, options)) {
            probs.push_back(path + " '" + s + "' is not one of " + joined(options));
        }
        return s;
    }

    int integer(const json& parent, const std::string& key, const std::string& path) {
        const json* v = req(parent, key, path);
        int out = 0;
        if (v != nullptr && !toInt(*v, out)) probs.push_back(path + " must be an int");
        return out;
    }

    int64_t integer64(const json& parent, const std::string& key, const std::string& path) {
        const json* v = req(parent, key, path);
        int64_t out = 0;
        if (v != nullptr && !toInt64(*v, out)) probs.push_back(path + " must be an int");
        return out;
    }

    double number(const json& parent, const std::string& key, const std::string& path) {
        const json* v = req(parent, key, path);
        double out = 0;
        if (v != nullptr && !toNum(*v, out)) probs.push_back(path + " must be a number");
        return out;
    }

    template <size_t N>
    std::array<double, N> numbers(const json& parent, const std::string& key, const std::string& path) {
        const json* v = req(parent, key, path);
        std::array<double, N> out{};
        if (v != nullptr && !toNums(*v, out)) {
            probs.push_back(path + " must be an array of " + std::to_string(N) + " numbers");
        }
        return out;
    }

    // Nullable keys: absent or null both read as null (the writer always emits them).

    std::optional<std::string> optStr(const json& parent, const std::string& key, const std::string& path) {
        const json* v = opt(parent, key);
        if (v == nullptr) return std::nullopt;
        if (!v->is_string()) {
            probs.push_back(path + " must be a string or null");
            return std::nullopt;
        }
        return v->get<std::string>();
    }

    /** A nullable `file` key: a string must be a bare file name. */
    void optFileName(const json& parent, const std::string& path) {
        const std::optional<std::string> name = optStr(parent, "file", path);
        if (name && !isBareFileName(*name)) {
            probs.push_back(path + " '" + *name +
                            "' must be a bare file name (no path separator, not absolute, not . or ..)");
        }
    }

    std::optional<double> optNum(const json& parent, const std::string& key, const std::string& path) {
        const json* v = opt(parent, key);
        double out = 0;
        if (v == nullptr) return std::nullopt;
        if (!toNum(*v, out)) {
            probs.push_back(path + " must be a number or null");
            return std::nullopt;
        }
        return out;
    }

    std::optional<bool> optBool(const json& parent, const std::string& key, const std::string& path) {
        const json* v = opt(parent, key);
        if (v == nullptr) return std::nullopt;
        if (!v->is_boolean()) {
            probs.push_back(path + " must be a bool or null");
            return std::nullopt;
        }
        return v->get<bool>();
    }

    void optInt(const json& parent, const std::string& key, const std::string& path) {
        const json* v = opt(parent, key);
        int out = 0;
        if (v != nullptr && !toInt(*v, out)) probs.push_back(path + " must be an int or null");
    }

    template <size_t N>
    void optNumbers(const json& parent, const std::string& key, const std::string& path) {
        const json* v = opt(parent, key);
        std::array<double, N> out{};
        if (v != nullptr && !toNums(*v, out)) {
            probs.push_back(path + " must be null or an array of " + std::to_string(N) + " numbers");
        }
    }

private:
    static const json& emptyObject() {
        static const json empty = json::object();
        return empty;
    }

    static const json* find(const json& parent, const std::string& key) {
        if (!parent.is_object()) return nullptr;
        const auto it = parent.find(key);
        return it == parent.end() ? nullptr : &*it;
    }

    const json* req(const json& parent, const std::string& key, const std::string& path) {
        const json* v = find(parent, key);
        if (v == nullptr) probs.push_back(path + " is missing");
        return v;
    }

    static const json* opt(const json& parent, const std::string& key) {
        const json* v = find(parent, key);
        return (v == nullptr || v->is_null()) ? nullptr : v;
    }
};

void readNoise(Reader& r, const json& noise, Calibration& c) {
    r.str(noise, "model", "noise.model");

    if (const json* isos = r.arr(noise, "isos", "noise.isos")) {
        if (isos->empty()) r.probs.push_back("noise.isos must not be empty");
        std::optional<int> last;
        for (size_t i = 0; i < isos->size(); ++i) {
            const std::string p = "noise.isos[" + std::to_string(i) + "]";
            const json& e = (*isos)[i];
            if (!e.is_object()) {
                r.probs.push_back(p + " must be an object");
                continue;
            }
            NoiseIsoEntry n;
            const size_t before = r.probs.size();
            n.iso = r.integer(e, "iso", p + ".iso");
            if (r.probs.size() == before) {
                if (last && n.iso <= *last) {
                    r.probs.push_back("noise.isos must be ascending and unique (" + p + ".iso " +
                                      std::to_string(n.iso) + " follows " + std::to_string(*last) + ")");
                }
                last = n.iso;
            }
            n.exposureNs = r.integer64(e, "exposureNs", p + ".exposureNs");
            for (const char* k : {"a", "b"}) {
                const size_t b0 = r.probs.size();
                const auto v = r.numbers<4>(e, k, p + "." + k);
                if (r.probs.size() == b0) {
                    for (double x : v) {
                        if (x < 0) {
                            r.probs.push_back(p + "." + k + " must be >= 0");
                            break;
                        }
                    }
                }
                (k[0] == 'a' ? n.a : n.b) = v;
            }
            n.signalRangeDn = r.numbers<2>(e, "signalRangeDn", p + ".signalRangeDn");
            n.points = r.integer(e, "points", p + ".points");
            n.fitRmsRelative = r.number(e, "fitRmsRelative", p + ".fitRmsRelative");
            n.fitQuality = r.choice(e, "fitQuality", p + ".fitQuality", kFitQualities);
            n.spatialCorrelationFactor = r.number(e, "spatialCorrelationFactor", p + ".spatialCorrelationFactor");
            n.noiseShape = r.numbers<8>(e, "noiseShape", p + ".noiseShape");
            n.halRatio = r.optNum(e, "halRatio", p + ".halRatio");
            c.noise.push_back(n);
        }
    }

    if (const json* dark = r.arr(noise, "darkCurrent", "noise.darkCurrent")) {
        std::optional<int> last;
        for (size_t i = 0; i < dark->size(); ++i) {
            const std::string p = "noise.darkCurrent[" + std::to_string(i) + "]";
            const json& e = (*dark)[i];
            if (!e.is_object()) {
                r.probs.push_back(p + " must be an object");
                continue;
            }
            DarkCurrentEntry d;
            const size_t before = r.probs.size();
            d.iso = r.integer(e, "iso", p + ".iso");
            if (r.probs.size() == before) {
                if (last && d.iso < *last) r.probs.push_back("noise.darkCurrent must be sorted by iso (" + p + ")");
                last = d.iso;
            }
            std::optional<size_t> n;
            if (const json* ex = r.arr(e, "exposuresNs", p + ".exposuresNs")) {
                bool ok = true;
                for (const json& x : *ex) {
                    int64_t t = 0;
                    if (!toInt64(x, t)) {
                        ok = false;
                        break;
                    }
                    d.exposuresNs.push_back(t);
                }
                if (!ok) {
                    r.probs.push_back(p + ".exposuresNs must be a list of ints");
                } else if (d.exposuresNs.size() < 2) {
                    r.probs.push_back(p + ".exposuresNs needs at least 2 entries");
                } else {
                    bool ascending = true;
                    for (size_t k = 1; k < d.exposuresNs.size(); ++k) ascending &= d.exposuresNs[k] > d.exposuresNs[k - 1];
                    if (!ascending) {
                        r.probs.push_back(p + ".exposuresNs must be ascending");
                    } else {
                        n = d.exposuresNs.size();
                    }
                }
            }
            for (const char* k : {"varianceDn2", "meanOffsetDn"}) {
                auto& rows = std::string(k) == "varianceDn2" ? d.varianceDn2 : d.meanOffsetDn;
                const std::string kp = p + "." + k;
                const json* v = e.is_object() && e.contains(k) ? &e.at(k) : nullptr;
                bool ok = v != nullptr && v->is_array();
                if (ok) {
                    for (const json& row : *v) {
                        std::array<double, 4> a{};
                        if (!toNums(row, a)) {
                            ok = false;
                            break;
                        }
                        rows.push_back(a);
                    }
                }
                if (!ok) {
                    r.probs.push_back(kp + " must be a list of arrays of 4 numbers");
                } else if (n && rows.size() != *n) {
                    r.probs.push_back(kp + " length " + std::to_string(rows.size()) +
                                      " does not match exposuresNs length " + std::to_string(*n));
                }
            }
            c.darkCurrent.push_back(d);
        }
    }
}

/** Parses and checks calibration.json (schema already verified). Problems go to r.probs. */
Calibration readDocument(Reader& r, const json& doc) {
    Calibration c;
    c.schemaVersion = kCalibrationSchemaVersion;
    c.cameraId = r.str(doc, "cameraId", "cameraId");
    c.createdAt = r.str(doc, "createdAt", "createdAt");
    r.str(doc, "toolVersion", "toolVersion");
    c.source = r.str(doc, "source", "source");
    if (const json* ids = r.arr(doc, "runIds", "runIds")) {
        for (const json& x : *ids) {
            if (!x.is_string()) {
                r.probs.push_back("runIds must be a list of strings");
                break;
            }
        }
    }
    const json& device = r.obj(doc, "device", "device");
    c.model = r.str(device, "model", "device.model");
    c.buildFingerprint = r.str(device, "buildFingerprint", "device.buildFingerprint");

    const json& sensor = r.obj(doc, "sensor", "sensor");
    c.sensor.width = r.integer(sensor, "width", "sensor.width");
    c.sensor.height = r.integer(sensor, "height", "sensor.height");
    c.sensor.cfa = r.choice(sensor, "cfa", "sensor.cfa", kCfaPatterns);
    c.sensor.whiteLevel = r.integer(sensor, "whiteLevel", "sensor.whiteLevel");
    c.sensor.blackLevel = r.numbers<4>(sensor, "blackLevel", "sensor.blackLevel");
    r.str(doc, "channelOrder", "channelOrder");

    readNoise(r, r.obj(doc, "noise", "noise"), c);

    const json& hp = r.obj(doc, "hotPixels", "hotPixels");
    c.hotPixelStatus = r.choice(hp, "status", "hotPixels.status", kStatuses);
    r.optStr(hp, "reason", "hotPixels.reason");
    r.optFileName(hp, "hotPixels.file");
    r.integer(hp, "count", "hotPixels.count");
    c.hotPixelDetectionSigma = r.number(hp, "detectionSigma", "hotPixels.detectionSigma");
    if (const json* isos = r.arr(hp, "isos", "hotPixels.isos")) {
        for (const json& x : *isos) {
            int v = 0;
            if (!toInt(x, v)) {
                r.probs.push_back("hotPixels.isos must be a list of ints");
                break;
            }
        }
    }
    r.integer64(hp, "maxExposureNs", "hotPixels.maxExposureNs");

    const json& sh = r.obj(doc, "shading", "shading");
    c.shading.status = r.choice(sh, "status", "shading.status", kStatuses);
    c.shading.reason = r.optStr(sh, "reason", "shading.reason").value_or("");
    r.optFileName(sh, "shading.file");
    c.shading.rawShadingApplied = r.optBool(sh, "rawShadingApplied", "shading.rawShadingApplied");
    r.optNumbers<4>(sh, "rawCornerToCentre", "shading.rawCornerToCentre");
    r.optNumbers<4>(sh, "halMapCornerToCentre", "shading.halMapCornerToCentre");
    r.optInt(sh, "iso", "shading.iso");
    c.shading.gridWidth = r.integer(sh, "gridWidth", "shading.gridWidth");
    c.shading.gridHeight = r.integer(sh, "gridHeight", "shading.gridHeight");

    const json& hal = r.obj(doc, "halHotPixelCorrection", "halHotPixelCorrection");
    c.halHotPixelVerdict = r.choice(hal, "verdict", "halHotPixelCorrection.verdict", kVerdicts);
    r.optStr(hal, "reason", "halHotPixelCorrection.reason");
    r.integer(hal, "offCount", "halHotPixelCorrection.offCount");
    r.integer(hal, "onCount", "halHotPixelCorrection.onCount");

    const json& colour = r.obj(doc, "colour", "colour");
    r.str(colour, "status", "colour.status");
    r.str(colour, "reason", "colour.reason");

    if (const json* skipped = r.arr(doc, "skipped", "skipped")) {
        for (const json& x : *skipped) {
            if (!x.is_object() || !x.contains("item") || !x.contains("reason") || !x.at("item").is_string() ||
                !x.at("reason").is_string()) {
                r.probs.push_back("skipped must be a list of {item, reason} objects");
                c.skipped.clear();
                break;
            }
            c.skipped.emplace_back(x.at("item").get<std::string>(), x.at("reason").get<std::string>());
        }
    }
    return c;
}

// ---------------------------------------------------------------- binaries

uint32_t u32le(const std::vector<unsigned char>& d, size_t at) {
    return static_cast<uint32_t>(d[at]) | (static_cast<uint32_t>(d[at + 1]) << 8) |
           (static_cast<uint32_t>(d[at + 2]) << 16) | (static_cast<uint32_t>(d[at + 3]) << 24);
}

uint16_t u16le(const std::vector<unsigned char>& d, size_t at) {
    return static_cast<uint16_t>(d[at] | (d[at + 1] << 8));
}

float f32le(const std::vector<unsigned char>& d, size_t at) {
    const uint32_t bits = u32le(d, at);
    float f = 0;
    static_assert(sizeof(f) == sizeof(bits), "float must be 32-bit");
    std::memcpy(&f, &bits, sizeof(f));
    return f;
}

std::string fourcc(const std::vector<unsigned char>& d) { return std::string(d.begin(), d.begin() + 4); }

struct BinaryError {
    CalibrationError code = CalibrationError::kNone;
    std::string message;
};

/** Reads a binary named by `<key>.file`; sets err when the file name is null or the file is absent. */
std::vector<unsigned char> readBinary(const fs::path& dir, const json& section, const std::string& key,
                                      std::string& name, BinaryError& err) {
    const auto it = section.find("file");
    if (it == section.end() || !it->is_string()) {
        err = {CalibrationError::kMalformed, key + ".file is null but " + key + ".status is measured"};
        return {};
    }
    name = it->get<std::string>();
    if (!isBareFileName(name)) {
        err = {CalibrationError::kMalformed, key + ".file '" + name + "' must be a bare file name"};
        return {};
    }
    const fs::path path = dir / name;
    std::error_code ec;
    if (!fs::is_regular_file(path, ec)) {
        err = {CalibrationError::kMissingFile, name + " is missing (" + key + ".status is measured)"};
        return {};
    }
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        err = {CalibrationError::kMissingFile, name + " cannot be opened"};
        return {};
    }
    std::vector<unsigned char> data((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    if (in.bad()) err = {CalibrationError::kBadBinary, name + " could not be read"};
    return data;
}

BinaryError readHotPixels(const fs::path& dir, const json& doc, Calibration& c) {
    BinaryError err;
    std::string name;
    const auto data = readBinary(dir, doc.at("hotPixels"), "hotPixels", name, err);
    if (err.code != CalibrationError::kNone) return err;
    auto bad = [&](const std::string& m) { return BinaryError{CalibrationError::kBadBinary, m}; };
    if (data.size() < 12) return bad(name + " is shorter than its 12 byte header");
    if (fourcc(data) != "ECHP") return bad(name + " has wrong magic (expected ECHP)");
    const uint32_t version = u32le(data, 4);
    if (version != 1) return bad(name + " has format version " + std::to_string(version) + " (expected 1)");
    const uint64_t count = u32le(data, 8);
    const uint64_t expectedSize = 12 + 12 * count;
    if (data.size() != expectedSize) {
        return bad(name + " size " + std::to_string(data.size()) + " does not match 12 + 12 * count (" +
                   std::to_string(expectedSize) + ")");
    }
    const int64_t jsonCount = doc.at("hotPixels").at("count").get<int64_t>();
    if (static_cast<int64_t>(count) != jsonCount) {
        return bad("hotPixels.count " + std::to_string(jsonCount) + " does not match the " + std::to_string(count) +
                   " records in " + name);
    }
    const int w = c.sensor.width, h = c.sensor.height;
    std::vector<HotPixel> pixels;
    pixels.reserve(count);
    for (uint64_t i = 0; i < count; ++i) {
        const size_t at = 12 + 12 * i;
        HotPixel p;
        p.x = u16le(data, at);
        p.y = u16le(data, at + 2);
        p.offsetDn100 = f32le(data, at + 4);
        p.rateDnPerS100 = f32le(data, at + 8);
        if (p.x >= w || p.y >= h) {
            return bad(name + " has a record outside the " + std::to_string(w) + "x" + std::to_string(h) + " sensor");
        }
        if (!std::isfinite(p.offsetDn100) || !std::isfinite(p.rateDnPerS100)) {
            return bad(name + " has a non-finite offset or rate");
        }
        if (!pixels.empty()) {
            const HotPixel& q = pixels.back();
            const uint32_t kp = (static_cast<uint32_t>(p.y) << 16) | p.x, kq = (static_cast<uint32_t>(q.y) << 16) | q.x;
            if (kp == kq) return bad(name + " has duplicate records");
            if (kp < kq) return bad(name + " records are not sorted by (y, x)");
        }
        pixels.push_back(p);
    }
    c.hotPixels = std::move(pixels);
    return err;
}

BinaryError readShading(const fs::path& dir, const json& doc, Calibration& c) {
    BinaryError err;
    std::string name;
    const auto data = readBinary(dir, doc.at("shading"), "shading", name, err);
    if (err.code != CalibrationError::kNone) return err;
    auto bad = [&](const std::string& m) { return BinaryError{CalibrationError::kBadBinary, m}; };
    if (data.size() < 16) return bad(name + " is shorter than its 16 byte header");
    if (fourcc(data) != "ECSG") return bad(name + " has wrong magic (expected ECSG)");
    const uint32_t version = u32le(data, 4);
    if (version != 1) return bad(name + " has format version " + std::to_string(version) + " (expected 1)");
    const uint64_t gw = u32le(data, 8), gh = u32le(data, 12);
    const int jw = c.shading.gridWidth, jh = c.shading.gridHeight;
    if (jw < 0 || jh < 0 || gw != static_cast<uint64_t>(jw) || gh != static_cast<uint64_t>(jh)) {
        return bad(name + " grid " + std::to_string(gw) + "x" + std::to_string(gh) +
                   " does not match shading.gridWidth x gridHeight " + std::to_string(jw) + "x" + std::to_string(jh));
    }
    if (gw < 2 || gh < 2) {
        return bad("shading grid " + std::to_string(gw) + "x" + std::to_string(gh) + " must be at least 2x2");
    }
    // gw and gh equal non-negative ints, so gw * gh cannot overflow; compare in records of 16 bytes.
    if ((data.size() - 16) % 16 != 0 || (data.size() - 16) / 16 != gw * gh) {
        return bad(name + " size " + std::to_string(data.size()) + " does not match 16 + 16 * w * h (" +
                   std::to_string(gw) + "x" + std::to_string(gh) + ")");
    }
    const uint64_t n = gw * gh * 4;
    std::vector<float> gains(n);
    for (uint64_t i = 0; i < n; ++i) {
        gains[i] = f32le(data, 16 + 4 * i);
        if (!std::isfinite(gains[i]) || !(gains[i] > 0)) return bad(name + " has a gain that is not finite and > 0");
    }
    c.shading.gains = std::move(gains);
    return err;
}

std::string joinProblems(const std::vector<std::string>& probs) {
    std::string s;
    for (size_t i = 0; i < probs.size(); ++i) s += (i ? "; " : "") + probs[i];
    return s;
}

CalibrationLoad fail(CalibrationError code, std::string message) {
    CalibrationLoad r;
    r.error = code;
    r.message = std::move(message);
    return r;
}

CalibrationLoad load(const std::string& cameraDir) {
    const fs::path dir(cameraDir);
    const fs::path path = dir / kJsonFile;
    std::error_code ec;
    if (!fs::is_regular_file(path, ec)) {
        return fail(CalibrationError::kNotFound, std::string(kJsonFile) + " does not exist in " + cameraDir);
    }
    std::ifstream in(path, std::ios::binary);
    if (!in) return fail(CalibrationError::kNotFound, std::string(kJsonFile) + " cannot be opened in " + cameraDir);
    const std::string text((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());

    const json doc = json::parse(text, nullptr, /*allow_exceptions=*/false);
    if (doc.is_discarded()) return fail(CalibrationError::kMalformed, std::string(kJsonFile) + " does not parse");
    if (!doc.is_object()) return fail(CalibrationError::kMalformed, std::string(kJsonFile) + " must contain a JSON object");

    // The version is checked first, so a schema 2 document is refused whatever else it holds.
    const auto sv = doc.find("schemaVersion");
    int64_t version = 0;
    if (sv == doc.end() || !toInt64(*sv, version)) {
        return fail(CalibrationError::kMalformed, "schemaVersion is missing or not an int");
    }
    if (version != kCalibrationSchemaVersion) {
        return fail(CalibrationError::kUnsupportedSchema, "calibration schema " + std::to_string(version) +
                                                              " is not supported (expected " +
                                                              std::to_string(kCalibrationSchemaVersion) + ")");
    }

    Reader reader;
    Calibration c = readDocument(reader, doc);
    if (!reader.probs.empty()) return fail(CalibrationError::kMalformed, joinProblems(reader.probs));

    if (c.hotPixelStatus == "measured") {
        const BinaryError e = readHotPixels(dir, doc, c);
        if (e.code != CalibrationError::kNone) return fail(e.code, e.message);
    }
    if (c.shading.status == "measured") {
        const BinaryError e = readShading(dir, doc, c);
        if (e.code != CalibrationError::kNone) return fail(e.code, e.message);
    }

    CalibrationLoad r;
    r.calibration = std::move(c);
    return r;
}

}  // namespace

CalibrationLoad loadCalibration(const std::string& cameraDir) {
    try {
        return load(cameraDir);
    } catch (const std::exception& e) {
        return fail(CalibrationError::kMalformed, std::string("calibration could not be read: ") + e.what());
    } catch (...) {
        return fail(CalibrationError::kMalformed, "calibration could not be read: unknown error");
    }
}

}  // namespace edgecam
