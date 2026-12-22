#include "colour.h"

#include <algorithm>
#include <cmath>
#include <optional>

namespace edgecam {

namespace {

using Mat3 = std::array<double, 9>;
using Vec3 = std::array<double, 3>;

// XYZ (D50) to linear sRGB (Bradford-adapted), spec D10 fallback.
constexpr Mat3 kXyzD50ToSrgb = {3.1338561, -1.6168667, -0.4906146, -0.9787684, 1.9161415, 0.0334540,
                                0.0719453, -0.2289914, 1.4052427};

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, "colourFor: " + message}; }

}  // namespace

int cfaColour(Cfa cfa, int position) {   // 0 R, 1 G, 2 B
    static constexpr int kPat[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
    return kPat[static_cast<int>(cfa)][position];
}

void applyWhiteBalanceGains(const std::array<double, 3>& gains, Cfa cfa, ColourSetup* setup) {
    for (int p = 0; p < 4; ++p) setup->wbPerPosition[size_t(p)] = float(gains[size_t(cfaColour(cfa, p))]);
}

namespace {

// DNG CalibrationIlluminant (EXIF LightSource) to correlated colour temperature: the two the device writes.
std::optional<double> illuminantCct(int code) {
    switch (code) {
        case 17: return 2856.0;   // Standard light A
        case 21: return 6504.0;   // D65
        default: return std::nullopt;
    }
}

Mat3 mix(const Mat3& a, const Mat3& b, double w) {   // w a + (1 - w) b
    Mat3 r{};
    for (size_t i = 0; i < 9; ++i) r[i] = w * a[i] + (1 - w) * b[i];
    return r;
}

Mat3 mul(const Mat3& a, const Mat3& b) {
    Mat3 r{};
    for (int i = 0; i < 3; ++i)
        for (int j = 0; j < 3; ++j)
            for (int k = 0; k < 3; ++k) r[size_t(3 * i + j)] += a[size_t(3 * i + k)] * b[size_t(3 * k + j)];
    return r;
}

std::optional<Vec3> solve(const Mat3& m, const Vec3& v) {   // m x = v by Cramer's rule
    const double det = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6]);
    if (!std::isfinite(det) || std::abs(det) < 1e-12) return std::nullopt;
    auto detWith = [&](int col) {
        Mat3 c = m;
        for (int r = 0; r < 3; ++r) c[size_t(3 * r + col)] = v[size_t(r)];
        return c[0] * (c[4] * c[8] - c[5] * c[7]) - c[1] * (c[3] * c[8] - c[5] * c[6]) + c[2] * (c[3] * c[7] - c[4] * c[6]);
    };
    return Vec3{detWith(0) / det, detWith(1) / det, detWith(2) / det};
}

// McCamy (1992): CCT from CIE 1931 xy.
double mccamyCct(double x, double y) {
    const double n = (x - 0.3320) / (0.1858 - y);
    return 449.0 * n * n * n + 3525.0 * n * n + 6823.3 * n + 5520.33;
}

// D10 fallback weight of matrix 1: the neutral mapped to XYZ through the inverse of the 1/CCT-interpolated ColorMatrix,
// its CCT by McCamy, w = (1/cct - 1/cct2) / (1/cct1 - 1/cct2) clamped to [0, 1]; two iterations from the midpoint.
std::optional<double> forwardWeight(const Mat3& cm1, const Mat3& cm2, double cct1, double cct2, const Vec3& neutral) {
    if (cct1 == cct2) return 1.0;
    double w = 0.5;
    for (int iteration = 0; iteration < 2; ++iteration) {
        const std::optional<Vec3> xyz = solve(mix(cm1, cm2, w), neutral);
        if (!xyz) return std::nullopt;
        const double sum = (*xyz)[0] + (*xyz)[1] + (*xyz)[2];
        if (!std::isfinite(sum) || sum <= 0) return std::nullopt;
        const double cct = mccamyCct((*xyz)[0] / sum, (*xyz)[1] / sum);
        if (!std::isfinite(cct) || cct <= 0) return std::nullopt;
        w = std::clamp((1 / cct - 1 / cct2) / (1 / cct1 - 1 / cct2), 0.0, 1.0);
    }
    return w;
}

}  // namespace

Status colourFor(const FrameMetadata& ref, const DngColorInfo& dng, Cfa cfa, ColourSetup* out) {
    if (out == nullptr) return invalid("no output");
    const std::array<float, 3>& n = ref.neutral;
    for (float v : n)
        if (!std::isfinite(v) || !(v > 0)) return invalid("neutral (" + std::to_string(n[0]) + ", " + std::to_string(n[1]) + ", " +
                                                          std::to_string(n[2]) + ") must be finite and positive");

    ColourSetup c;
    // Spec 6.6 step 3: gains 1 / neutral_c divided by the green gain.
    applyWhiteBalanceGains({double(n[1]) / n[0], 1, double(n[1]) / n[2]}, cfa, &c);

    if (ref.colorTransform) {
        c.ccm = *ref.colorTransform;
        c.source = "colorTransform";
        *out = c;
        return {};
    }

    const bool fm1 = dng.forwardMatrix1.has_value(), fm2 = dng.forwardMatrix2.has_value();
    if (!fm1 && !fm2) return invalid("no colour matrix: no colorTransform and no DNG ForwardMatrix");
    Mat3 fm{};
    if (fm1 && fm2) {
        if (!dng.colorMatrix1 || !dng.colorMatrix2)
            return invalid("no colour matrix for the colour temperature: ForwardMatrix1/2 need ColorMatrix1/2");
        const std::optional<double> cct1 = illuminantCct(dng.calibrationIlluminant1), cct2 = illuminantCct(dng.calibrationIlluminant2);
        if (!cct1 || !cct2)
            return invalid("unsupported CalibrationIlluminant " + std::to_string(dng.calibrationIlluminant1) + "/" +
                           std::to_string(dng.calibrationIlluminant2) + " (supported: 17 A, 21 D65)");
        const std::optional<double> w = forwardWeight(*dng.colorMatrix1, *dng.colorMatrix2, *cct1, *cct2, Vec3{n[0], n[1], n[2]});
        if (!w) return invalid("the neutral does not map to a colour temperature through ColorMatrix1/2");
        fm = mix(*dng.forwardMatrix1, *dng.forwardMatrix2, *w);
    } else {
        fm = fm1 ? *dng.forwardMatrix1 : *dng.forwardMatrix2;   // one matrix: no interpolation
    }
    const Mat3 ccm = mul(kXyzD50ToSrgb, fm);
    for (size_t i = 0; i < 9; ++i) {
        if (!std::isfinite(ccm[i])) return invalid("DNG ForwardMatrix is not finite");
        c.ccm[i] = float(ccm[i]);
    }
    c.source = "dng-forward-matrix";
    *out = c;
    return {};
}

}  // namespace edgecam
