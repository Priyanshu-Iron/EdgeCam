// burst.json and DNG colour info as JSON strings (M3 spec section 5.1): burstInputFromManifest, dngColorInfoFromJson,
// dngColorInfoToJson.
#include <gtest/gtest.h>

#include <string>

#include <nlohmann/json.hpp>

#include "edgecam/io.h"
#include "synthetic.h"

using namespace edgecam;
using namespace edgecam::testing;
using nlohmann::json;

namespace {

json smallManifest() {
    SyntheticSpec spec;
    spec.width = 64;
    spec.height = 48;
    spec.frames = 4;
    const std::string dir = makeTempDir("manifest_json_errors");
    EXPECT_TRUE(writeSyntheticFolder(makeSyntheticBurst(spec), dir).ok());
    return json::parse(readFile(dir + "/burst.json"));
}

Status fromManifest(const json& doc, BurstInput* out) { return burstInputFromManifest(doc.dump(), DngColorInfo{}, out); }

bool contains(const std::string& s, const std::string& part) { return s.find(part) != std::string::npos; }

}  // namespace

TEST(ManifestJson, MatchesFolderLoader) {
    SyntheticSpec spec;
    spec.width = 64;
    spec.height = 48;
    spec.frames = 8;
    const std::string dir = makeTempDir("manifest_json_matches");
    ASSERT_TRUE(writeSyntheticFolder(makeSyntheticBurst(spec), dir).ok());
    BurstInput loaded;
    ASSERT_TRUE(loadBurstFolder(dir, 15, &loaded).ok());

    BurstInput m;
    const Status s = burstInputFromManifest(readFile(dir + "/burst.json"), loaded.color, &m);
    ASSERT_TRUE(s.ok()) << s.message;
    EXPECT_EQ(m.cameraId, loaded.cameraId);
    EXPECT_EQ(m.model, loaded.model);
    EXPECT_EQ(m.buildFingerprint, loaded.buildFingerprint);
    EXPECT_EQ(m.width, loaded.width);
    EXPECT_EQ(m.height, loaded.height);
    EXPECT_EQ(m.cfa, loaded.cfa);
    EXPECT_TRUE(m.pixels.empty());
    EXPECT_EQ(m.shutterTimestampNs, 0);
    EXPECT_EQ(m.color.colorMatrix1, loaded.color.colorMatrix1);
    EXPECT_EQ(m.color.uniqueCameraModel, loaded.color.uniqueCameraModel);
    ASSERT_EQ(m.frames.size(), loaded.frames.size());
    for (size_t i = 0; i < m.frames.size(); ++i) {
        const FrameMetadata &x = m.frames[i], &y = loaded.frames[i];
        EXPECT_EQ(x.timestampNs, y.timestampNs);
        EXPECT_EQ(x.exposureNs, y.exposureNs);
        EXPECT_EQ(x.iso, y.iso);
        EXPECT_EQ(x.blackLevel, y.blackLevel);
        EXPECT_EQ(x.whiteLevel, y.whiteLevel);
        EXPECT_EQ(x.halNoiseProfile, y.halNoiseProfile);
        EXPECT_EQ(x.neutral, y.neutral);
        EXPECT_EQ(x.colorTransform, y.colorTransform);
        EXPECT_EQ(x.manifestIndex, y.manifestIndex);
        EXPECT_EQ(x.manifestIndex, int(i));
        EXPECT_EQ(x.role, FrameRole::kBase);
    }
}

TEST(ManifestJson, Errors) {
    const json base = smallManifest();
    BurstInput out;

    json incomplete = base;
    incomplete["frames"][2]["complete"] = false;
    Status s = fromManifest(incomplete, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "memory frames must be complete (frame 2)")) << s.message;

    json dropped = base;
    dropped["frames"][1]["dropped"] = true;
    s = fromManifest(dropped, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "(frame 1)")) << s.message;

    json order = base;
    order["frames"][0]["sensorTimestampNs"] = 3;
    order["frames"][1]["sensorTimestampNs"] = 2;
    s = fromManifest(order, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "frames not in timestamp order")) << s.message;

    json sideways = base;
    sideways["frames"][3]["bracketRole"] = "sideways";
    s = fromManifest(sideways, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "bracketRole")) << s.message;

    json missing = base;
    missing.erase("width");
    s = fromManifest(missing, &out);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "width")) << s.message;

    EXPECT_EQ(burstInputFromManifest("{not json", DngColorInfo{}, &out).code, StatusCode::kInvalidInput);

    json longRole = base;
    longRole["frames"][3]["bracketRole"] = "long";
    longRole["frames"][0]["bracketRole"] = "base";
    s = fromManifest(longRole, &out);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_EQ(out.frames.size(), 4u);
    EXPECT_EQ(out.frames[0].role, FrameRole::kBase);
    EXPECT_EQ(out.frames[1].role, FrameRole::kBase);
    EXPECT_EQ(out.frames[3].role, FrameRole::kLong);
}

TEST(ColorJson, RoundTrip) {
    DngColorInfo c;
    c.colorMatrix1 = std::array<double, 9>{0.7, -0.1, 0.05, -0.3, 1.1, 0.2, 0.01, 0.1, 0.9};
    c.colorMatrix2 = std::array<double, 9>{0.6123456789012345, -0.2, 0.15, -0.4, 1.2, 0.1, 0.02, 0.15, 1.0 / 3};
    c.forwardMatrix1 = std::nullopt;
    c.forwardMatrix2 = std::array<double, 9>{0.4, 0.4, 0.15, 0.25, 0.6, 0.15, 0.05, 0.05, 0.75};
    c.calibrationIlluminant1 = 21;
    c.calibrationIlluminant2 = 17;
    c.defaultCropOrigin = {8, 8};
    c.defaultCropSize = {4080, 3056};
    c.make = "motorola";
    c.model = "motorola edge 70";
    c.uniqueCameraModel = "motorola edge 70-motorola-motorola";

    const std::string text = dngColorInfoToJson(c);
    const json j = json::parse(text);
    for (const char* key : {"colorMatrix1", "colorMatrix2", "forwardMatrix1", "forwardMatrix2", "calibrationIlluminant1",
                            "calibrationIlluminant2", "defaultCropOrigin", "defaultCropSize", "make", "model",
                            "uniqueCameraModel"})
        EXPECT_TRUE(j.contains(key)) << key;
    EXPECT_TRUE(j["forwardMatrix1"].is_null());

    DngColorInfo back;
    const Status s = dngColorInfoFromJson(text, &back);
    ASSERT_TRUE(s.ok()) << s.message;
    EXPECT_EQ(back.colorMatrix1, c.colorMatrix1);
    EXPECT_EQ(back.colorMatrix2, c.colorMatrix2);
    EXPECT_EQ(back.forwardMatrix1, c.forwardMatrix1);
    EXPECT_EQ(back.forwardMatrix2, c.forwardMatrix2);
    EXPECT_EQ(back.calibrationIlluminant1, 21);
    EXPECT_EQ(back.calibrationIlluminant2, 17);
    EXPECT_EQ(back.defaultCropOrigin, c.defaultCropOrigin);
    EXPECT_EQ(back.defaultCropSize, c.defaultCropSize);
    EXPECT_EQ(back.make, c.make);
    EXPECT_EQ(back.model, c.model);
    EXPECT_EQ(back.uniqueCameraModel, c.uniqueCameraModel);

    json noCrop = j;
    noCrop.erase("defaultCropSize");
    DngColorInfo untouched;
    const Status e = dngColorInfoFromJson(noCrop.dump(), &untouched);
    EXPECT_EQ(e.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(e.message, "defaultCropSize")) << e.message;

    json shortMatrix = j;
    shortMatrix["colorMatrix1"] = json::array({1, 2, 3});
    const Status e2 = dngColorInfoFromJson(shortMatrix.dump(), &untouched);
    EXPECT_EQ(e2.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(e2.message, "colorMatrix1")) << e2.message;
    EXPECT_EQ(dngColorInfoFromJson("[]", &untouched).code, StatusCode::kInvalidInput);
}

// M4 Task 4: the optional per-frame "lensAperture" (number) sets fNumber; absent stays empty.
TEST(ManifestJson, Aperture) {
    json doc = smallManifest();
    doc["frames"][1]["lensAperture"] = 1.8;
    BurstInput m;
    const Status s = fromManifest(doc, &m);
    ASSERT_TRUE(s.ok()) << s.message;
    ASSERT_TRUE(m.frames[1].fNumber.has_value());
    EXPECT_DOUBLE_EQ(*m.frames[1].fNumber, 1.8);
    EXPECT_FALSE(m.frames[0].fNumber.has_value());
    doc["frames"][0]["lensAperture"] = nullptr;   // null is absent
    ASSERT_TRUE(fromManifest(doc, &m).ok());
    EXPECT_FALSE(m.frames[0].fNumber.has_value());

    // Ruling (Task 4 review): a value <= 0 is absent, not a refusal; a non-number is still refused.
    for (const json& unusable : {json(0), json(-2.0)}) {
        json d = smallManifest();
        d["frames"][2]["lensAperture"] = unusable;
        const Status e = fromManifest(d, &m);
        ASSERT_TRUE(e.ok()) << unusable.dump() << ": " << e.message;
        EXPECT_FALSE(m.frames[2].fNumber.has_value()) << unusable.dump();
    }
    json d = smallManifest();
    d["frames"][2]["lensAperture"] = "f/1.8";
    const Status e = fromManifest(d, &m);
    EXPECT_EQ(e.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(e.message, "lensAperture")) << e.message;
}
