// applyParamsJson (M3 spec section 5.1): merges a JSON object into ModeParams by field name; validates the M3 fields.
#include <gtest/gtest.h>

#include <string>

#include "edgecam/params.h"

using namespace edgecam;

namespace {

bool contains(const std::string& s, const std::string& part) { return s.find(part) != std::string::npos; }

}  // namespace

TEST(Params, MergesNested) {
    ModeParams p;
    const Status s = applyParamsJson(R"({"bracket":{"enabled":false,"motionSigma":2.5},"gainMap":{"maxBoost":8},"maxFrames":6})", &p);
    ASSERT_TRUE(s.ok()) << s.message;
    EXPECT_FALSE(p.bracket.enabled);
    EXPECT_EQ(p.bracket.motionSigma, 2.5);
    EXPECT_EQ(p.gainMap.maxBoost, 8.0);
    EXPECT_EQ(p.maxFrames, 6);

    // Everything else keeps its default.
    const ModeParams d;
    EXPECT_EQ(p.bracket.clipFraction, d.bracket.clipFraction);
    EXPECT_EQ(p.bracket.ratioTolerance, d.bracket.ratioTolerance);
    EXPECT_EQ(p.bracket.minRatio, d.bracket.minRatio);
    EXPECT_EQ(p.gainMap.enabled, d.gainMap.enabled);
    EXPECT_EQ(p.gainMap.downscale, d.gainMap.downscale);
    EXPECT_EQ(p.gainMap.epsilon, d.gainMap.epsilon);
    EXPECT_EQ(p.memoryBudgetBytes, d.memoryBudgetBytes);
    EXPECT_EQ(p.merge.temporalStrength, d.merge.temporalStrength);
    EXPECT_EQ(p.finish.brightness, d.finish.brightness);
    EXPECT_TRUE(p.produceLinear);

    // M2 fields still merge, including a null brightness (auto).
    ModeParams q;
    q.finish.brightness = 2.0;
    ASSERT_TRUE(applyParamsJson(R"({"finish":{"brightness":null,"contrast":0.3},"align":{"searchRadiusFine":1}})", &q).ok());
    EXPECT_FALSE(q.finish.brightness.has_value());
    EXPECT_EQ(q.finish.contrast, 0.3);
    EXPECT_EQ(q.align.searchRadiusFine, 1);
}

TEST(Params, Errors) {
    ModeParams p;
    Status s = applyParamsJson(R"({"gainMap":{"bogus":1}})", &p);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "unknown parameter gainMap.bogus")) << s.message;

    s = applyParamsJson(R"({"maxFrames":"many"})", &p);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "maxFrames")) << s.message;

    s = applyParamsJson(R"({"bracket":{"enabled":1}})", &p);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "bracket.enabled")) << s.message;

    s = applyParamsJson(R"({"bracket": 3})", &p);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "bracket")) << s.message;

    EXPECT_EQ(applyParamsJson("{not json", &p).code, StatusCode::kInvalidInput);
    EXPECT_EQ(applyParamsJson("[1]", &p).code, StatusCode::kInvalidInput);

    // A refused document changes nothing, not even the fields before the bad one.
    ModeParams r;
    EXPECT_FALSE(applyParamsJson(R"({"maxFrames":4,"merge":{"bogus":1}})", &r).ok());
    EXPECT_EQ(r.maxFrames, ModeParams{}.maxFrames);
}

TEST(Params, ValidatesM3Fields) {
    struct Case { const char* json; const char* field; };
    const Case cases[] = {
        {R"({"gainMap":{"maxBoost":1}})", "gainMap.maxBoost"},
        {R"({"gainMap":{"downscale":0}})", "gainMap.downscale"},
        {R"({"gainMap":{"epsilon":0}})", "gainMap.epsilon"},
        {R"({"bracket":{"motionSigma":0}})", "bracket.motionSigma"},
        {R"({"bracket":{"clipFraction":0}})", "bracket.clipFraction"},
        {R"({"bracket":{"clipFraction":1.01}})", "bracket.clipFraction"},
        {R"({"bracket":{"minRatio":1}})", "bracket.minRatio"},
        {R"({"bracket":{"ratioTolerance":-0.1}})", "bracket.ratioTolerance"},
    };
    for (const Case& c : cases) {
        ModeParams p;
        const Status s = applyParamsJson(c.json, &p);
        EXPECT_EQ(s.code, StatusCode::kInvalidInput) << c.json;
        EXPECT_TRUE(contains(s.message, c.field)) << c.json << ": " << s.message;
    }
    EXPECT_TRUE(validateModeParams(ModeParams{}).ok());
    ModeParams edge;
    ASSERT_TRUE(applyParamsJson(R"({"bracket":{"clipFraction":1,"ratioTolerance":0},"gainMap":{"downscale":1}})", &edge).ok());
    // The same check on params set in code.
    ModeParams bad;
    bad.gainMap.maxBoost = 0.5;
    const Status s = validateModeParams(bad);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "gainMap.maxBoost")) << s.message;
}

// M4 Task 4: referenceRule and blurRescue (spec 5.1); bad values refused naming the field (ruling N22).
TEST(Params, NightNames) {
    ModeParams p;
    Status s = applyParamsJson(R"({"referenceRule":"sharpestAll","blurRescue":{"enabled":true,"rejectBelow":0.4}})", &p);
    ASSERT_TRUE(s.ok()) << s.message;
    EXPECT_EQ(p.referenceRule, ReferenceRule::kSharpestAll);
    EXPECT_TRUE(p.blurRescue.enabled);
    EXPECT_EQ(p.blurRescue.rejectBelow, 0.4);
    const BlurRescueParams d;
    EXPECT_EQ(p.blurRescue.fullAbove, d.fullAbove);
    EXPECT_EQ(p.blurRescue.minFrames, d.minFrames);
    EXPECT_EQ(p.blurRescue.floorWeight, d.floorWeight);
    EXPECT_EQ(p.blurRescue.minDetailRatio, d.minDetailRatio);
    ASSERT_TRUE(applyParamsJson(R"({"referenceRule":"auto","blurRescue":{"fullAbove":0.9,"minFrames":4,"floorWeight":0.3,"minDetailRatio":1}})", &p).ok());
    EXPECT_EQ(p.referenceRule, ReferenceRule::kAuto);
    EXPECT_EQ(p.blurRescue.fullAbove, 0.9);
    EXPECT_EQ(p.blurRescue.minFrames, 4);
    EXPECT_EQ(p.blurRescue.floorWeight, 0.3);
    EXPECT_EQ(p.blurRescue.minDetailRatio, 1.0);

    // Defaults: M2/M3 behaviour.
    EXPECT_EQ(ModeParams{}.referenceRule, ReferenceRule::kAuto);
    EXPECT_FALSE(ModeParams{}.blurRescue.enabled);

    ModeParams q;
    s = applyParamsJson(R"({"referenceRule":"middle"})", &q);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_EQ(s.message, "referenceRule must be auto or sharpestAll");
    s = applyParamsJson(R"({"referenceRule":3})", &q);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_TRUE(contains(s.message, "referenceRule")) << s.message;
    s = applyParamsJson(R"({"blurRescue":{"fullAbove":0.3}})", &q);
    EXPECT_EQ(s.code, StatusCode::kInvalidInput);
    EXPECT_EQ(s.message, "blurRescue.fullAbove must exceed rejectBelow");
    s = applyParamsJson(R"({"blurRescue":{"bogus":1}})", &q);
    EXPECT_TRUE(contains(s.message, "unknown parameter blurRescue.bogus")) << s.message;
    EXPECT_EQ(q.referenceRule, ReferenceRule::kAuto);
    EXPECT_FALSE(q.blurRescue.enabled);

    struct Case { const char* json; const char* field; };
    const Case cases[] = {
        {R"({"blurRescue":{"rejectBelow":-0.1}})", "blurRescue.rejectBelow"},
        {R"({"blurRescue":{"rejectBelow":1}})", "blurRescue.rejectBelow"},
        {R"({"blurRescue":{"fullAbove":1.5}})", "blurRescue.fullAbove"},
        {R"({"blurRescue":{"minFrames":0}})", "blurRescue.minFrames"},
        {R"({"blurRescue":{"floorWeight":0}})", "blurRescue.floorWeight"},
        {R"({"blurRescue":{"floorWeight":1.5}})", "blurRescue.floorWeight"},
        {R"({"blurRescue":{"minDetailRatio":-1}})", "blurRescue.minDetailRatio"},
        {R"({"blurRescue":{"enabled":1}})", "blurRescue.enabled"},
    };
    for (const Case& c : cases) {
        ModeParams r;
        const Status st = applyParamsJson(c.json, &r);
        EXPECT_EQ(st.code, StatusCode::kInvalidInput) << c.json;
        EXPECT_TRUE(contains(st.message, c.field)) << c.json << ": " << st.message;
    }
    // validateModeParams refuses the same values set directly.
    ModeParams v;
    v.blurRescue.minFrames = -2;
    EXPECT_TRUE(contains(validateModeParams(v).message, "blurRescue.minFrames"));
}
