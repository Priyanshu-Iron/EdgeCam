#include "synthetic.h"

#include <algorithm>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <random>

#include <nlohmann/json.hpp>

#include "../src/tiff.h"

namespace fs = std::filesystem;
using nlohmann::json;

namespace edgecam::testing {
namespace {

constexpr int kBlack = 64, kWhite = 1023;
constexpr double kGain[3] = {1.0, 0.8, 0.6};   // R, G, B

int cfaColour(Cfa cfa, int x, int y) {         // 0 R, 1 G, 2 B
    static constexpr int kPat[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
    return kPat[static_cast<int>(cfa)][(y & 1) * 2 + (x & 1)];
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

int wrap(int v, int n) { return ((v % n) + n) % n; }

// Textured periodic scene (SyntheticSpec::textured): 120 waves, |f| log-uniform in [1, min(w, h) / 6] cycles, in
// proportion to each side so that both axes reach wavelengths of about 6 raw pixels; amplitude 1 / sqrt(|f|); the sum
// is scaled to mean meanDn and standard deviation 0.4 meanDn (floored at 0.05 meanDn). Fine detail at every pyramid
// level, so tile alignment has texture to lock on at L0 and content at L3.
std::vector<double> makeTexturedScene(int width, int height, uint32_t seed, double meanDn) {
    std::mt19937 rng(seed * 7919u + 17u);
    std::uniform_real_distribution<double> uni(0.0, 1.0);
    const int kWaves = 120;
    struct Wave { int fx, fy; double phase, amp; };
    std::vector<Wave> waves;
    const double side = std::min(width, height);
    const double fmax = std::max(2.0, side / 6.0);
    for (int i = 0; i < kWaves; ++i) {
        Wave w;
        const double r = std::exp(uni(rng) * std::log(fmax)), theta = uni(rng) * M_PI;
        w.fx = static_cast<int>(std::lround(r * std::cos(theta) * width / side));
        w.fy = static_cast<int>(std::lround(r * std::sin(theta) * height / side));
        if (w.fx == 0 && w.fy == 0) w.fx = 1;
        w.phase = uni(rng) * 2 * M_PI;
        w.amp = 1.0 / std::sqrt(std::hypot(w.fx, w.fy));
        waves.push_back(w);
    }
    std::vector<double> scene(static_cast<size_t>(width) * height);
    double sum = 0, sumSq = 0;
    for (int y = 0; y < height; ++y)
        for (int x = 0; x < width; ++x) {
            double v = 0;
            for (const Wave& w : waves)
                v += w.amp * std::cos(2 * M_PI * (double(w.fx) * x / width + double(w.fy) * y / height) + w.phase);
            scene[static_cast<size_t>(y) * width + x] = v;
            sum += v;
            sumSq += v * v;
        }
    const double n = static_cast<double>(scene.size()), mean = sum / n;
    const double sd = std::sqrt(std::max(1e-12, sumSq / n - mean * mean));
    for (double& v : scene) v = std::max(meanDn * (1.0 + 0.4 * (v - mean) / sd), 0.05 * meanDn);
    return scene;
}

// Periodic scene on the width x height torus: a sum of sinusoids with at most 12 cycles across the frame, so a
// shifted frame is an exact integer-shifted copy and the content is band-limited (wavelength >= ~16 px).
std::vector<double> makeScene(int width, int height, uint32_t seed, double meanDn) {
    std::mt19937 rng(seed * 7919u + 17u);
    std::uniform_real_distribution<double> uni(0.0, 1.0);
    const int kWaves = 40;
    struct Wave { int fx, fy; double phase, amp; };
    std::vector<Wave> waves;
    double ampSum = 0;
    const int maxFx = std::min(12, width / 16), maxFy = std::min(12, height / 16);
    for (int i = 0; i < kWaves; ++i) {
        Wave w;
        w.fx = static_cast<int>(uni(rng) * (2 * maxFx + 1)) - maxFx;
        w.fy = static_cast<int>(uni(rng) * (maxFy + 1));
        if (w.fx == 0 && w.fy == 0) w.fx = 1;
        w.phase = uni(rng) * 2 * M_PI;
        w.amp = 1.0 / (1.0 + std::hypot(w.fx, w.fy));
        ampSum += w.amp;
        waves.push_back(w);
    }
    std::vector<double> scene(static_cast<size_t>(width) * height);
    for (int y = 0; y < height; ++y)
        for (int x = 0; x < width; ++x) {
            double v = 0;
            for (const Wave& w : waves)
                v += w.amp * std::cos(2 * M_PI * (double(w.fx) * x / width + double(w.fy) * y / height) + w.phase);
            scene[static_cast<size_t>(y) * width + x] = meanDn * (1.0 + 0.6 * v / ampSum * 2.0);
        }
    for (double& v : scene) v = std::max(v, 0.05 * meanDn);
    return scene;
}

// The clean scene of spec (DN above black, before the colour gains).
std::vector<double> sceneFor(const SyntheticSpec& spec) {
    if (spec.flat) return std::vector<double>(static_cast<size_t>(spec.width) * spec.height, spec.meanDn);
    return spec.textured ? makeTexturedScene(spec.width, spec.height, spec.seed, spec.meanDn)
                         : makeScene(spec.width, spec.height, spec.seed, spec.meanDn);
}

}  // namespace

SyntheticBurst makeSyntheticBurst(const SyntheticSpec& spec) {
    SyntheticBurst out;
    BurstInput& in = out.input;
    const int w = spec.width, h = spec.height;
    const size_t frameSize = static_cast<size_t>(w) * h;
    const std::vector<double> scene = sceneFor(spec);
    in.cameraId = "0"; in.model = "synthetic"; in.buildFingerprint = "synthetic/fingerprint";
    in.width = w; in.height = h; in.cfa = spec.cfa;
    in.pixels.assign(frameSize * spec.frames, 0);
    out.cleanReference.assign(frameSize, 0.f);
    std::mt19937 rng(spec.seed);
    std::normal_distribution<double> gauss(0.0, 1.0);
    const double span = kWhite - kBlack;
    for (int f = 0; f < spec.frames; ++f) {
        const std::array<int, 2> sh = f < static_cast<int>(spec.shiftsRaw.size()) ? spec.shiftsRaw[size_t(f)] : std::array<int, 2>{0, 0};
        uint16_t* dst = in.pixels.data() + frameSize * f;
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                int sx = x - sh[0], sy = y - sh[1];
                double scale = 1.0;
                if (f > 0 && spec.moving && x >= spec.moving->x0 && x < spec.moving->x0 + spec.moving->width &&
                    y >= spec.moving->y0 && y < spec.moving->y0 + spec.moving->height) {
                    sx -= spec.moving->shiftRaw[0]; sy -= spec.moving->shiftRaw[1];
                    scale = spec.moving->brightness;
                }
                // Region content may land on a different CFA phase; keep the colour gain of the sensor site.
                const double s = scale * scene[static_cast<size_t>(wrap(sy, h)) * w + wrap(sx, w)] * kGain[cfaColour(spec.cfa, x, y)];
                if (f == 0) out.cleanReference[static_cast<size_t>(y) * w + x] = static_cast<float>(s);
                double v = s;
                if (spec.noise) v += std::sqrt(std::max(0.0, spec.a * s + spec.b)) * gauss(rng);
                dst[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(std::lround(std::clamp(kBlack + v, 0.0, double(kWhite))));
            }
        FrameMetadata m;
        m.timestampNs = 1'000'000'000LL + int64_t(f) * 33'333'333LL;
        m.exposureNs = spec.exposureNs; m.iso = spec.iso;
        m.blackLevel = {float(kBlack), float(kBlack), float(kBlack), float(kBlack)};
        m.whiteLevel = kWhite;
        m.halNoiseProfile = std::array<double, 8>{spec.a / span, spec.b / (span * span), spec.a / span, spec.b / (span * span),
                                                  spec.a / span, spec.b / (span * span), spec.a / span, spec.b / (span * span)};
        m.neutral = {float(kGain[0] / kGain[1]), 1.0f, float(kGain[2] / kGain[1])};   // camera response to grey, G = 1
        m.fNumber = spec.fNumber;
        if (spec.colorTransform) m.colorTransform = std::array<float, 9>{1.859375f, -0.890625f, 0.0234375f, -0.234375f, 1.578125f, -0.34375f, 0.0859375f, -0.8203125f, 1.734375f};
        in.frames.push_back(m);
    }
    DngColorInfo& c = in.color;
    c.colorMatrix1 = std::array<double, 9>{0.7, -0.1, 0.05, -0.3, 1.1, 0.2, 0.01, 0.1, 0.9};
    c.colorMatrix2 = std::array<double, 9>{0.6, -0.2, 0.15, -0.4, 1.2, 0.1, 0.02, 0.15, 0.8};
    c.forwardMatrix1 = std::array<double, 9>{0.5469, 0.3, 0.1, 0.2, 0.7, 0.1, 0.0, 0.1, 0.8};
    c.forwardMatrix2 = std::array<double, 9>{0.4, 0.4, 0.15, 0.25, 0.6, 0.15, 0.05, 0.05, 0.75};
    c.calibrationIlluminant1 = 17; c.calibrationIlluminant2 = 21;
    c.defaultCropOrigin = {8, 8}; c.defaultCropSize = {std::max(0, w - 16), std::max(0, h - 16)};
    c.make = "Synthetic"; c.model = "synthetic"; c.uniqueCameraModel = "Synthetic Camera";
    return out;
}

void appendLongFrame(SyntheticBurst& burst, const SyntheticSpec& spec, const LongFrameSpec& longSpec) {
    BurstInput& in = burst.input;
    const int w = spec.width, h = spec.height;
    const size_t frameSize = static_cast<size_t>(w) * h;
    const std::vector<double> scene = sceneFor(spec);
    std::mt19937 rng(longSpec.seed);
    std::normal_distribution<double> gauss(0.0, 1.0);
    const size_t offset = in.pixels.size();
    in.pixels.resize(offset + frameSize);
    uint16_t* dst = in.pixels.data() + offset;
    const std::optional<MovingRegion>& mv = longSpec.moving;
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            int sx = x - longSpec.shiftRaw[0], sy = y - longSpec.shiftRaw[1];
            double scale = 1.0;
            if (mv && x >= mv->x0 && x < mv->x0 + mv->width && y >= mv->y0 && y < mv->y0 + mv->height) {
                sx -= mv->shiftRaw[0]; sy -= mv->shiftRaw[1];
                scale = mv->brightness;
            }
            const double s = longSpec.ratio * scale * scene[static_cast<size_t>(wrap(sy, h)) * w + wrap(sx, w)] *
                             kGain[cfaColour(spec.cfa, x, y)];
            double v = s;
            if (spec.noise) v += std::sqrt(std::max(0.0, spec.a * s + spec.b)) * gauss(rng);
            dst[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(std::lround(std::clamp(kBlack + v, 0.0, double(kWhite))));
        }
    FrameMetadata m = in.frames.empty() ? FrameMetadata{} : in.frames.front();
    m.timestampNs = (in.frames.empty() ? 1'000'000'000LL : in.frames.back().timestampNs) + 33'333'333LL;
    m.exposureNs = static_cast<int64_t>(std::llround(double(spec.exposureNs) * longSpec.ratio));
    m.iso = spec.iso;
    m.manifestIndex = -1;
    m.role = FrameRole::kLong;
    in.frames.push_back(m);
}

void blurFrameHorizontally(SyntheticBurst& burst, int frame, int k) {
    BurstInput& in = burst.input;
    const int w = in.width, h = in.height, half = (k - 1) / 2;
    uint16_t* px = in.pixels.data() + size_t(frame) * size_t(w) * size_t(h);
    std::vector<uint16_t> row(static_cast<size_t>(w));
    for (int y = 0; y < h; ++y) {
        uint16_t* r = px + size_t(y) * w;
        std::copy(r, r + w, row.begin());
        for (int x = 0; x < w; ++x) {
            const int lo = x & 1, hi = (w - 1) - (((w - 1) ^ x) & 1);   // first and last column of x's colour
            double sum = 0;
            for (int j = -half; j <= half; ++j) sum += row[size_t(std::clamp(x + 2 * j, lo, hi))];
            r[x] = static_cast<uint16_t>(std::lround(sum / k));
        }
    }
}

std::string readFile(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return {};
    return std::string((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
}

Status writeSyntheticFolder(const SyntheticBurst& burst, const std::string& folder) {
    try {
        const BurstInput& in = burst.input;
        fs::create_directories(folder);
        const size_t frameSize = static_cast<size_t>(in.width) * in.height;
        json doc = {{"schemaVersion", 1}, {"model", in.model}, {"buildFingerprint", in.buildFingerprint}, {"cameraId", in.cameraId},
                    {"captureFormat", "RAW16"}, {"width", in.width}, {"height", in.height}, {"cfa", cfaName(in.cfa)}};
        json frames = json::array();
        for (size_t i = 0; i < in.frames.size(); ++i) {
            const FrameMetadata& m = in.frames[i];
            char name[32];
            std::snprintf(name, sizeof name, "frame_%02zu.dng", i);
            tiff::DngWriteSpec ws;
            ws.width = in.width; ws.height = in.height; ws.cfa = in.cfa; ws.pixels = in.pixels.data() + frameSize * i;
            ws.blackLevel = {m.blackLevel[0], m.blackLevel[1], m.blackLevel[2], m.blackLevel[3]}; ws.whiteLevel = m.whiteLevel; ws.asShotNeutral = m.neutral; ws.color = in.color;
            ws.exposureSeconds = double(m.exposureNs) * 1e-9; ws.iso = m.iso; ws.software = "edgecam-test";
            ws.fNumber = m.fNumber;
            Status s = tiff::writeDng((fs::path(folder) / name).string(), ws);
            if (!s.ok()) return s;
            json f = {{"file", name}, {"complete", true}, {"dropped", false}, {"sensorTimestampNs", m.timestampNs},
                      {"exposureTimeNs", m.exposureNs}, {"iso", m.iso},
                      {"blackLevel", json::array({64, 64, 64, 64})},
                      {"dynamicBlackLevel", m.blackLevel}, {"whiteLevel", m.whiteLevel}, {"dynamicWhiteLevel", m.whiteLevel},
                      {"neutralPoint", m.neutral}};
            if (m.halNoiseProfile) f["noiseProfile"] = *m.halNoiseProfile;
            if (m.colorTransform) f["colorTransform"] = *m.colorTransform;
            if (m.role == FrameRole::kLong) f["bracketRole"] = "long";
            frames.push_back(f);
        }
        doc["frames"] = frames;
        std::ofstream out(fs::path(folder) / "burst.json");
        out << doc.dump(2);
        if (!out) return {StatusCode::kInternal, "cannot write burst.json in " + folder};
        return {};
    } catch (const std::exception& e) {
        return {StatusCode::kInternal, std::string("writeSyntheticFolder: ") + e.what()};
    }
}

std::string writeSyntheticCalibration(const SyntheticSpec& spec, const std::string& storeRoot) {
    const fs::path dir = fs::path(storeRoot) / "0";
    fs::create_directories(dir);
    auto rep = [](double v) { return json::array({v, v, v, v}); };
    json iso = {{"iso", spec.iso}, {"exposureNs", spec.exposureNs}, {"a", rep(spec.a)}, {"b", rep(spec.b)},
                {"signalRangeDn", json::array({1.0, 900.0})}, {"points", 20}, {"fitRmsRelative", 0.02},
                {"fitQuality", "good"}, {"spatialCorrelationFactor", 1.0}, {"noiseShape", spec.noiseShape}, {"halRatio", nullptr}};
    json doc = {
        {"schemaVersion", 1}, {"cameraId", "0"}, {"createdAt", "2026-12-11T00:00:00Z"}, {"toolVersion", "synthetic"},
        {"source", "calibration-run"}, {"runIds", json::array({"synthetic"})},
        {"device", {{"model", "synthetic"}, {"buildFingerprint", "synthetic/fingerprint"}}},
        {"sensor", {{"width", spec.width}, {"height", spec.height}, {"cfa", cfaName(spec.cfa)}, {"whiteLevel", kWhite},
                    {"blackLevel", json::array({64, 64, 64, 64})}}},
        {"channelOrder", "cfaPosition"},
        {"noise", {{"model", "variance = a * signal + b"}, {"isos", json::array({iso})}, {"darkCurrent", json::array()}}},
        {"hotPixels", {{"status", "skipped"}, {"reason", "synthetic"}, {"file", nullptr}, {"count", 0}, {"detectionSigma", 8.0},
                       {"isos", json::array()}, {"maxExposureNs", 0}}},
        {"shading", {{"status", "skipped"}, {"reason", "synthetic"}, {"rawShadingApplied", nullptr}, {"file", nullptr},
                     {"gridWidth", 0}, {"gridHeight", 0}}},
        {"halHotPixelCorrection", {{"verdict", "inconclusive"}, {"reason", "synthetic"}, {"offCount", 0}, {"onCount", 0}}},
        {"colour", {{"status", "skipped"}, {"reason", "synthetic"}}},
        {"skipped", json::array()}};
    std::ofstream out(dir / "calibration.json");
    out << doc.dump(2);
    return dir.string();
}

std::string makeTempDir(const std::string& name) {
    const fs::path dir = fs::temp_directory_path() / "edgecam_test" / name;
    std::error_code ec;
    fs::remove_all(dir, ec);
    fs::create_directories(dir);
    return dir.string();
}

}  // namespace edgecam::testing
