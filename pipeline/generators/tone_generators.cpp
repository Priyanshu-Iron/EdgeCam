// Local tone mapping by exposure fusion (spec 6.6 step 7): Mertens, Kautz and Van Reeth 2007 over two synthetic
// exposures of the same luminance, as in HDR+ (Hasinoff et al. 2016). Clean-room from the papers.
//
//   hl_fusion_inputs   rgb (linear, x, y, c), gain, compression ->
//                        y           = 0.2126 R + 0.7152 G + 0.0722 B                       (linear, no gain)
//                        shortEnc    = srgb(clamp(gain y, 0, 1))
//                        longEnc     = srgb(clamp(compression gain y, 0, 1))
//                        weightShort = ws / (ws + wl + 1e-6), w = exp(-(v - 0.5)^2 / (2 0.2^2)); the long weight is
//                                      1 - weightShort
//   hl_pyr_down_f32    out(i, j) = sum_ab k_a k_b in(2i + a - 2, 2j + b - 2), k = [1 4 6 4 1] / 16, edges repeated;
//                      the caller sizes out ceil(w / 2) x ceil(h / 2)
//   hl_pyr_up_f32      out = 4 x (k * k) applied to the zero-inserted coarse image (coarse edges repeated), at the
//                      output buffer's size and region (the caller passes the target size, or a strip of it)
//   hl_fusion_level    W (Gs - upGs) + (1 - W)(Gl - upGl)                       (pointwise)
//   hl_collapse_level  level + upCollapsed                                     (pointwise)
//
// The up-sampler is evaluated in polyphase form: per dimension, an even output 2i takes (c[i-1] + 6 c[i] + c[i+1]) / 8
// and an odd output 2i + 1 takes (c[i] + c[i+1]) / 2, which is exactly 2 x the [1 4 6 4 1] / 16 blur of the
// zero-inserted signal (the zero taps dropped).
//
// Schedules: rows in strips processed in parallel, vectorised along x; the separable passes are computed per strip.
#include "Halide.h"
#include "tone_common.h"

namespace {

using Halide::Expr;
using Halide::Func;
using Halide::TailStrategy;
using Halide::Var;

// Rows split into strips run in parallel, x vectorised; every pass of a generator uses this.
void stripSchedule(Halide::Func f, Var x, Var y, Var yo, Var yi, int vec, int strip) {
    f.split(y, yo, yi, strip, TailStrategy::GuardWithIf).parallel(yo).vectorize(x, vec, TailStrategy::GuardWithIf);
}

class FusionInputsGenerator : public Halide::Generator<FusionInputsGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 32};

    Input<Buffer<float, 3>> rgb{"rgb"};   // x, y, c; linear
    Input<float> gain{"gain", 1.f};
    Input<float> compression{"compression", 1.f};
    Output<Buffer<float, 2>> y{"y"};
    Output<Buffer<float, 2>> shortEnc{"shortEnc"};
    Output<Buffer<float, 2>> longEnc{"longEnc"};
    Output<Buffer<float, 2>> weightShort{"weightShort"};

    void generate() {
        using edgecam_gen::srgbEncode;
        lum(x, yv) = edgecam_gen::luma(rgb(x, yv, 0), rgb(x, yv, 1), rgb(x, yv, 2));
        const Expr s = srgbEncode(Halide::clamp(gain * lum(x, yv), 0.f, 1.f));
        const Expr l = srgbEncode(Halide::clamp(compression * gain * lum(x, yv), 0.f, 1.f));
        auto wellExposed = [](const Expr& v) { return Halide::exp(-(v - 0.5f) * (v - 0.5f) * (1.f / (2.f * 0.2f * 0.2f))); };
        y(x, yv) = lum(x, yv);
        shortEnc(x, yv) = s;
        longEnc(x, yv) = l;
        const Expr ws = wellExposed(s), wl = wellExposed(l);
        weightShort(x, yv) = ws / (ws + wl + 1e-6f);
    }

    void schedule() {
        rgb.dim(0).set_min(0).dim(1).set_min(0).dim(2).set_bounds(0, 3);
        for (Output<Buffer<float, 2>>* o : {&y, &shortEnc, &longEnc, &weightShort}) stripSchedule(*o, x, yv, yo, yi, vec, strip);
    }

private:
    Var x{"x"}, yv{"yv"}, yo{"yo"}, yi{"yi"};
    Func lum{"lum"};
};

class PyrDownGenerator : public Halide::Generator<PyrDownGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 16};

    Input<Buffer<float, 2>> in{"in"};
    Output<Buffer<float, 2>> out{"out"};

    void generate() {
        Func clamped = Halide::BoundaryConditions::repeat_edge(in);
        auto tap = [](const Expr& a, const Expr& b, const Expr& c, const Expr& d, const Expr& e) {
            return (a + e + 4.f * (b + d) + 6.f * c) * (1.f / 16.f);
        };
        bx(x, y) = tap(clamped(2 * x - 2, y), clamped(2 * x - 1, y), clamped(2 * x, y), clamped(2 * x + 1, y), clamped(2 * x + 2, y));
        out(x, y) = tap(bx(x, 2 * y - 2), bx(x, 2 * y - 1), bx(x, 2 * y), bx(x, 2 * y + 1), bx(x, 2 * y + 2));
    }

    void schedule() {
        in.dim(0).set_min(0).dim(1).set_min(0);
        out.dim(0).set_min(0).dim(1).set_min(0);
        stripSchedule(out, x, y, yo, yi, vec, strip);
        bx.compute_at(out, yo).vectorize(x, vec, TailStrategy::GuardWithIf);
    }

private:
    Var x{"x"}, y{"y"}, yo{"yo"}, yi{"yi"};
    Func bx{"bx"};
};

class PyrUpGenerator : public Halide::Generator<PyrUpGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 16};

    Input<Buffer<float, 2>> in{"in"};      // coarse
    Output<Buffer<float, 2>> out{"out"};   // target size (or a strip of it: any region)

    void generate() {
        Func c = Halide::BoundaryConditions::repeat_edge(in);
        auto interp = [](const Expr& isOdd, const Expr& m1, const Expr& c0, const Expr& p1) {
            return Halide::select(isOdd, (c0 + p1) * 0.5f, (m1 + 6.f * c0 + p1) * 0.125f);
        };
        // Floor division: y / 2 is floor(y / 2) for every integer in Halide.
        vy(x, y) = interp(y % 2 == 1, c(x, y / 2 - 1), c(x, y / 2), c(x, y / 2 + 1));
        out(x, y) = interp(x % 2 == 1, vy(x / 2 - 1, y), vy(x / 2, y), vy(x / 2 + 1, y));
    }

    void schedule() {
        in.dim(0).set_min(0).dim(1).set_min(0);
        stripSchedule(out, x, y, yo, yi, vec, strip);
        vy.compute_at(out, yo).vectorize(x, vec, TailStrategy::GuardWithIf);
    }

private:
    Var x{"x"}, y{"y"}, yo{"yo"}, yi{"yi"};
    Func vy{"vy"};
};

class FusionLevelGenerator : public Halide::Generator<FusionLevelGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 16};

    Input<Buffer<float, 2>> gs{"gs"};
    Input<Buffer<float, 2>> upGs{"upGs"};
    Input<Buffer<float, 2>> gl{"gl"};
    Input<Buffer<float, 2>> upGl{"upGl"};
    Input<Buffer<float, 2>> w{"w"};
    Output<Buffer<float, 2>> out{"out"};

    void generate() {
        const Expr ws = w(x, y);
        out(x, y) = ws * (gs(x, y) - upGs(x, y)) + (1.f - ws) * (gl(x, y) - upGl(x, y));
    }

    void schedule() { stripSchedule(out, x, y, yo, yi, vec, strip); }

private:
    Var x{"x"}, y{"y"}, yo{"yo"}, yi{"yi"};
};

class CollapseLevelGenerator : public Halide::Generator<CollapseLevelGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 16};

    Input<Buffer<float, 2>> level{"level"};
    Input<Buffer<float, 2>> upCollapsed{"upCollapsed"};
    Output<Buffer<float, 2>> out{"out"};

    void generate() { out(x, y) = level(x, y) + upCollapsed(x, y); }

    void schedule() { stripSchedule(out, x, y, yo, yi, vec, strip); }

private:
    Var x{"x"}, y{"y"}, yo{"yo"}, yi{"yi"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(FusionInputsGenerator, hl_fusion_inputs)
HALIDE_REGISTER_GENERATOR(PyrDownGenerator, hl_pyr_down_f32)
HALIDE_REGISTER_GENERATOR(PyrUpGenerator, hl_pyr_up_f32)
HALIDE_REGISTER_GENERATOR(FusionLevelGenerator, hl_fusion_level)
HALIDE_REGISTER_GENERATOR(CollapseLevelGenerator, hl_collapse_level)
