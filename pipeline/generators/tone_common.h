// Shared expressions of the tone and output generators (spec 6.6 steps 7 and 8).
#pragma once

#include "Halide.h"

namespace edgecam_gen {

// sRGB OETF (IEC 61966-2-1) of a linear value in [0, 1].
inline Halide::Expr srgbEncode(const Halide::Expr& v) {
    return Halide::select(v <= 0.0031308f, 12.92f * v, 1.055f * Halide::pow(v, 1.f / 2.4f) - 0.055f);
}

// Inverse of srgbEncode for an encoded value in [0, 1].
inline Halide::Expr srgbDecode(const Halide::Expr& v) {
    return Halide::select(v <= 0.04045f, v * (1.f / 12.92f), Halide::pow((v + 0.055f) * (1.f / 1.055f), 2.4f));
}

// Y of linear RGB (Rec. 709 / sRGB primaries). The single definition of luminance for the tone stage. strict_float: no
// multiply-add contraction or reordering, so (0.2126 r + 0.7152 g) + 0.0722 b rounds exactly as the C++ linearLuma
// (src/finish.cpp) and autoGain's Y is bit-identical to this one (test Tone.LumaMatchesGeneratorBitExactly).
inline Halide::Expr luma(const Halide::Expr& r, const Halide::Expr& g, const Halide::Expr& b) {
    return Halide::strict_float(0.2126f * r + 0.7152f * g + 0.0722f * b);
}

}  // namespace edgecam_gen
