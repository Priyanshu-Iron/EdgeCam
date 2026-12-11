// hl_finish_output: spec 6.6 steps 7 (ratio), 8, 9 and 10 on the full image, written for the crop only.
//
//   7.  r = srgb_inverse(clamp(F, 0, 1)) / max(gain Y, 1e-6);  RGB = clamp(RGB gain r, 0, 1)
//       (F is the collapsed fusion, which can stray just outside [0, 1]; the clamp keeps the inverse defined)
//   8.  e = srgb(RGB) per channel;  t = e + contrast (3e^2 - 2e^3 - e)
//   9.  L = mean(t_R, t_G, t_B);  t += amount (L - gauss(L));  clamp to [0, 1]
//       gauss is the separable kernel (odd length, at most 9 taps, sum 1) with the image edges repeated
//   10. out(x, y, c) = round_half_up(255 t_c(x + cropX, y + cropY))
//
// Every stage is evaluated in full-image coordinates (edges repeated at the full image's border, never the crop's), so
// a cropped output equals the same region of an uncropped one. out is interleaved RGB (c stride 1) of cropW x cropH.
//
// Schedule: output rows in strips processed in parallel; the toned RGB and the horizontal blur of L for a strip plus
// the kernel's apron are computed per strip, vectorised along x.
#include "Halide.h"
#include "tone_common.h"

namespace {

using Halide::Expr;
using Halide::Func;
using Halide::TailStrategy;
using Halide::Var;

class FinishOutputGenerator : public Halide::Generator<FinishOutputGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 32};

    Input<Buffer<float, 3>> rgb{"rgb"};       // x, y, c; linear
    Input<Buffer<float, 2>> y{"y"};           // linear Y (no gain)
    Input<Buffer<float, 2>> fused{"fused"};   // collapsed exposure fusion, sRGB-encoded
    Input<float> gain{"gain", 1.f};
    Input<float> contrast{"contrast", 0.f};
    Input<float> sharpenAmount{"sharpenAmount", 0.f};
    Input<Buffer<float, 1>> kernel{"kernel"};
    Input<int> cropX{"cropX", 0};
    Input<int> cropY{"cropY", 0};
    Input<int> cropW{"cropW", 1};
    Input<int> cropH{"cropH", 1};
    Output<Buffer<uint8_t, 3>> out{"out"};    // x, y, c; interleaved

    void generate() {
        const Expr w = rgb.dim(0).extent(), h = rgb.dim(1).extent();
        const Expr xc = Halide::clamp(x, 0, w - 1), yc = Halide::clamp(yv, 0, h - 1);

        // ---- 7: tone ratio applied to linear RGB; 8: encode and global tone ----
        const Expr r = edgecam_gen::srgbDecode(Halide::clamp(fused(xc, yc), 0.f, 1.f)) / Halide::max(gain * y(xc, yc), 1e-6f);
        auto toned = [&](int c) {
            const Expr e = edgecam_gen::srgbEncode(Halide::clamp(rgb(xc, yc, c) * gain * r, 0.f, 1.f));
            return e + contrast * (3.f * e * e - 2.f * e * e * e - e);
        };
        tone(x, yv) = Halide::Tuple(toned(0), toned(1), toned(2));

        // ---- 9: unsharp mask on the encoded mean ----
        lum(x, yv) = (tone(x, yv)[0] + tone(x, yv)[1] + tone(x, yv)[2]) * (1.f / 3.f);
        const Expr radius = kernel.dim(0).extent() / 2;
        Halide::RDom k(0, kernel.dim(0).extent(), "k");
        bx(x, yv) = 0.f;
        bx(x, yv) += kernel(k) * lum(x + k - radius, yv);
        blurred(x, yv) = 0.f;
        blurred(x, yv) += kernel(k) * bx(x, yv + k - radius);

        // ---- 10: crop and quantise ----
        const Expr sx = x + cropX, sy = yv + cropY;
        const Expr t = Halide::mux(ch, {tone(sx, sy)[0], tone(sx, sy)[1], tone(sx, sy)[2]});
        const Expr d = Halide::clamp(t + sharpenAmount * (lum(sx, sy) - blurred(sx, sy)), 0.f, 1.f);
        out(x, yv, ch) = Halide::cast<uint8_t>(Halide::floor(d * 255.f + 0.5f));
    }

    void schedule() {
        const int vw = vec;
        rgb.dim(0).set_min(0).dim(1).set_min(0).dim(2).set_bounds(0, 3);
        y.dim(0).set_min(0).dim(1).set_min(0);
        fused.dim(0).set_min(0).dim(1).set_min(0);
        kernel.dim(0).set_min(0);
        out.dim(0).set_bounds(0, cropW).set_stride(3);
        out.dim(1).set_bounds(0, cropH);
        out.dim(2).set_bounds(0, 3).set_stride(1);

        out.reorder(ch, x, yv)
            .bound(ch, 0, 3)
            .unroll(ch)
            .split(yv, yo, yi, strip, TailStrategy::GuardWithIf)
            .parallel(yo)
            .vectorize(x, vw, TailStrategy::GuardWithIf);
        tone.compute_at(out, yo).vectorize(x, vw, TailStrategy::GuardWithIf);
        lum.compute_at(out, yo).vectorize(x, vw, TailStrategy::GuardWithIf);
        bx.compute_at(out, yo).vectorize(x, vw, TailStrategy::GuardWithIf);
        bx.update().vectorize(x, vw, TailStrategy::GuardWithIf);
        blurred.compute_at(out, yi).vectorize(x, vw, TailStrategy::GuardWithIf);   // the vertical pass, per output row
        blurred.update().vectorize(x, vw, TailStrategy::GuardWithIf);
    }

private:
    Var x{"x"}, yv{"yv"}, ch{"c"}, yo{"yo"}, yi{"yi"};
    Func tone{"tone"}, lum{"lum"}, bx{"bx"}, blurred{"blurred"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(FinishOutputGenerator, hl_finish_output)
