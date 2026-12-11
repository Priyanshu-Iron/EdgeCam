// hl_gain_map: the Ultra HDR gain map (M3 spec 6.5), on blocks of downscale x downscale pixels of the finish's crop.
//
//   L(bx, by) = gain x mean over the block of y(x + cropX, y + cropY)       (y: the full-size linear Y, before the
//                                                                            brightness gain; ruling P3)
//   S(bx, by) = mean over the block of 0.2126 R' + 0.7152 G' + 0.0722 B',  c' = srgb_inverse(c / 255) of the 8-bit sdr
//   out       = round(255 log2(clamp((L + e) / (S + e), 1, maxBoost)) / log2(maxBoost))   (round half up: v >= 0)
// Blocks at the right and bottom edges that are cut by the crop average the pixels they contain. sdr is the crop
// (interleaved RGB, cropW x cropH = its extent); out must be ceil(cropW / downscale) x ceil(cropH / downscale).
//
// Schedule: output rows in strips processed in parallel, vectorised along bx; the block sums are computed per strip.
// srgb_inverse is a 256-entry table computed once.
#include "Halide.h"
#include "tone_common.h"

namespace {

using Halide::cast;
using Halide::Expr;
using Halide::Func;
using Halide::TailStrategy;
using Halide::Var;

class GainMapGenerator : public Halide::Generator<GainMapGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 8};

    Input<Buffer<float, 2>> y{"y"};            // full image, linear Y (no gain)
    Input<Buffer<uint8_t, 3>> sdr{"sdr"};      // x, y, c; interleaved; the crop
    Input<float> gain{"gain", 1.f};
    Input<int> cropX{"cropX", 0};
    Input<int> cropY{"cropY", 0};
    Input<int> downscale{"downscale", 4};
    Input<float> maxBoost{"maxBoost", 4.f};
    Input<float> epsilon{"epsilon", 1.f / 64};
    Output<Buffer<uint8_t, 2>> out{"out"};

    void generate() {
        const Expr cw = sdr.dim(0).extent(), ch = sdr.dim(1).extent();
        const Expr d = downscale;

        lut(i) = edgecam_gen::srgbDecode(cast<float>(i) * (1.f / 255.f));

        // Out-of-crop taps of an edge block read a clamped pixel and contribute 0.
        r = Halide::RDom(0, d, 0, d, "r");
        const Expr px = bx * d + r.x, py = by * d + r.y;
        const Expr inside = px < cw && py < ch;
        const Expr xc = Halide::min(px, cw - 1), yc = Halide::min(py, ch - 1);
        const Expr sceneTap = y(xc + cropX, yc + cropY);
        const Expr sdrTap = 0.2126f * lut(cast<int>(sdr(xc, yc, 0))) + 0.7152f * lut(cast<int>(sdr(xc, yc, 1))) +
                            0.0722f * lut(cast<int>(sdr(xc, yc, 2)));
        sums(bx, by) = Halide::Tuple(0.f, 0.f);
        sums(bx, by) = Halide::Tuple(sums(bx, by)[0] + Halide::select(inside, sceneTap, 0.f),
                                     sums(bx, by)[1] + Halide::select(inside, sdrTap, 0.f));

        const Expr n = cast<float>(Halide::min(d, cw - bx * d) * Halide::min(d, ch - by * d));
        const Expr L = gain * (sums(bx, by)[0] / n);
        const Expr S = sums(bx, by)[1] / n;
        const Expr ratio = Halide::clamp((L + epsilon) / (S + epsilon), 1.f, maxBoost);
        const Expr v = 255.f * Halide::log(ratio) / Halide::log(maxBoost);
        out(bx, by) = cast<uint8_t>(Halide::clamp(Halide::floor(v + 0.5f), 0.f, 255.f));
    }

    void schedule() {
        y.dim(0).set_min(0).dim(1).set_min(0);
        sdr.dim(0).set_min(0).set_stride(3);
        sdr.dim(1).set_min(0);
        sdr.dim(2).set_bounds(0, 3).set_stride(1);
        out.dim(0).set_min(0).dim(1).set_min(0);

        lut.compute_root().bound(i, 0, 256);
        out.split(by, byo, byi, strip, TailStrategy::GuardWithIf)
            .parallel(byo)
            .vectorize(bx, vec, TailStrategy::GuardWithIf);
        sums.compute_at(out, byo).vectorize(bx, vec, TailStrategy::GuardWithIf);
        sums.update().reorder(bx, r.x, r.y, by).vectorize(bx, vec, TailStrategy::GuardWithIf);
    }

private:
    Var bx{"bx"}, by{"by"}, byo{"byo"}, byi{"byi"}, i{"i"};
    Func lut{"lut"}, sums{"sums"};
    Halide::RDom r;   // the block, set in generate()
};

}  // namespace

HALIDE_REGISTER_GENERATOR(GainMapGenerator, hl_gain_map)
