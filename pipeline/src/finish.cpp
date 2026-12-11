#include "finish.h"

#include <HalideBuffer.h>

#include <cmath>
#include <string>

#include "hl_finish_linear.h"

namespace edgecam {

namespace {

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, "finishLinear: " + message}; }

std::string size3(int w, int h, int c) { return std::to_string(w) + "x" + std::to_string(h) + "x" + std::to_string(c); }

}  // namespace

ShadingDecision shadingFor(const Calibration* cal) {
    if (cal == nullptr) return {false, "no calibration"};
    const ShadingCalibration& s = cal->shading;
    if (s.status == "measured") {
        if (!s.rawShadingApplied.has_value()) return {false, "shading inconclusive"};   // the store cannot tell: never guess
        if (*s.rawShadingApplied) return {false, "raw already shaded"};
        return {true, "raw not shaded: gain map applied"};
    }
    if (s.status == "inconclusive") return {false, "shading inconclusive"};
    return {false, "shading skipped"};
}

Status finishLinear(const Image<float>& merged, const FrameMetadata& ref, Cfa cfa, const ColourSetup& colour,
                    const Calibration* cal, const ShadingDecision& shading, const FinishParams& params, Image<float>* rgb) {
    if (rgb == nullptr) return invalid("no output image");
    const int w = merged.width(), h = merged.height();
    if (merged.channels() != 1 || w < 4 || h < 4 || w % 2 != 0 || h % 2 != 0)
        return invalid("merged image is " + size3(w, h, merged.channels()) + ", expected even sizes of at least 4 and 1 channel");
    if (rgb->width() != w || rgb->height() != h || rgb->channels() != 3)
        return invalid("output image is " + size3(rgb->width(), rgb->height(), rgb->channels()) + ", expected " + size3(w, h, 3));

    // Step 1: the reference frame's white and the mean of its four black levels.
    double black = 0;
    for (float b : ref.blackLevel) black += double(b) / 4;
    const double span = double(ref.whiteLevel) - black;
    if (!std::isfinite(span) || !(span > 0))
        return invalid("white level " + std::to_string(ref.whiteLevel) + " is not above the black level " + std::to_string(black));

    const double strength = params.shadingStrength;
    if (!std::isfinite(strength) || strength < 0)
        return invalid("shadingStrength " + std::to_string(strength) + " must be finite and >= 0");
    for (float g : colour.wbPerPosition)
        if (!std::isfinite(g) || !(g > 0)) return invalid("white balance gains must be finite and positive");
    for (float v : colour.ccm)
        if (!std::isfinite(v)) return invalid("colour matrix must be finite");

    // Step 2's gain map: only on the decision to apply, and then it must be a measured map for this frame size.
    Halide::Runtime::Buffer<float> gains;
    if (shading.apply) {
        if (cal == nullptr) return invalid("shading decision says apply but there is no calibration");
        const ShadingCalibration& s = cal->shading;
        if (s.status != "measured" || s.gridWidth < 2 || s.gridHeight < 2 ||
            s.gains.size() != size_t(s.gridWidth) * size_t(s.gridHeight) * 4)
            return invalid("shading decision says apply but the calibration has no measured gain map");
        if (cal->sensor.width != w || cal->sensor.height != h)
            return invalid("gain map is for " + std::to_string(cal->sensor.width) + "x" + std::to_string(cal->sensor.height) +
                           " frames, the image is " + std::to_string(w) + "x" + std::to_string(h));
        for (float g : s.gains)
            if (!std::isfinite(g) || !(g > 0)) return invalid("gain map values must be finite and positive");
        // The generated function only reads the gains; the const_cast is confined to this view.
        gains = Halide::Runtime::Buffer<float>(const_cast<float*>(s.gains.data()), 4, s.gridWidth, s.gridHeight);
    } else {
        gains = Halide::Runtime::Buffer<float>(4, 2, 2);   // unused (applyShading 0)
        gains.fill(1.f);
    }

    Halide::Runtime::Buffer<float> wb(4), ccm(9);
    for (int p = 0; p < 4; ++p) wb(p) = colour.wbPerPosition[size_t(p)];
    for (int i = 0; i < 9; ++i) ccm(i) = colour.ccm[size_t(i)];

    Halide::Runtime::Buffer<float> in(const_cast<float*>(merged.data()), w, h);
    Halide::Runtime::Buffer<float> out = rgb->buffer();
    const int err = hl_finish_linear(in, gains, shading.apply ? 1 : 0, float(strength), wb, ccm, float(1.0 / span),
                                     static_cast<int>(cfa), out);
    if (err != 0) return {StatusCode::kInternal, "hl_finish_linear failed (" + std::to_string(err) + ")"};
    return {};
}

}  // namespace edgecam
