// hl_finish_linear: spec 6.6 steps 1 to 5 on the merged Bayer image (float DN above black), W x H, W and H even, >= 4.
//
//   1. x = bayer * scale                                       (scale = 1 / (white - black))
//   2. x *= gain_p(u, v)^shadingStrength when applyShading      (M1 spec 6.3: p the CFA position, (u, v) = (x/2, y/2)
//                                                                the plane pixel; grid point (gx, gy) at plane
//                                                                (gx (W/2 - 1) / (gridW - 1), gy (H/2 - 1) / (gridH - 1)),
//                                                                bilinear between points)
//   3. x = min(x * wb[p], 1)                                   (clipped highlights stay neutral)
//   4. Malvar, He and Cutler (2004) 5x5 demosaic, edges mirrored without repeating the edge sample (keeps the CFA phase)
//   5. rgb_c = max(0, sum_k ccm[3c + k] cam_k)
//
// gains is (4, gridW, gridH): the store's ((gy * gridW) + gx) * 4 + p layout. cfa: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR.
//
// Schedule: output rows in strips processed in parallel; the white-balanced mosaic and the demosaiced camera RGB of a
// strip (plus the 2-row apron) are computed per strip, vectorised along x.
#include "Halide.h"

namespace {

using Halide::cast;
using Halide::Expr;
using Halide::select;

class FinishLinearGenerator : public Halide::Generator<FinishLinearGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> strip{"strip", 32};

    Input<Buffer<float, 2>> bayer{"bayer"};          // x, y; DN above black
    Input<Buffer<float, 3>> gains{"gains"};          // 4, gridW, gridH
    Input<int> applyShading{"applyShading", 0};
    Input<float> shadingStrength{"shadingStrength", 1.f};
    Input<Buffer<float, 1>> wb{"wb"};                // 4, CFA position order
    Input<Buffer<float, 1>> ccm{"ccm"};              // 9, row-major
    Input<float> scale{"scale", 1.f};
    Input<int> cfa{"cfa", 0};
    Output<Buffer<float, 3>> rgb{"rgb"};             // x, y, c

    void generate() {
        const Expr w = bayer.dim(0).extent(), h = bayer.dim(1).extent();
        const Expr pos = (y % 2) * 2 + x % 2;

        // ---- 1 and 2: normalise and shading ----
        const Expr gw = gains.dim(1).extent(), gh = gains.dim(2).extent();
        const Expr gx = cast<float>(x / 2) * cast<float>(gw - 1) / cast<float>(w / 2 - 1);
        const Expr gy = cast<float>(y / 2) * cast<float>(gh - 1) / cast<float>(h / 2 - 1);
        const Expr x0 = Halide::clamp(cast<int>(Halide::floor(gx)), 0, gw - 2);
        const Expr y0 = Halide::clamp(cast<int>(Halide::floor(gy)), 0, gh - 2);
        const Expr fx = gx - cast<float>(x0), fy = gy - cast<float>(y0);
        const Expr g = (1.f - fy) * ((1.f - fx) * gains(pos, x0, y0) + fx * gains(pos, x0 + 1, y0)) +
                       fy * ((1.f - fx) * gains(pos, x0, y0 + 1) + fx * gains(pos, x0 + 1, y0 + 1));
        const Expr gain = select(applyShading != 0, select(shadingStrength == 1.f, g, Halide::pow(g, shadingStrength)), 1.f);

        // ---- 3: white balance, highlights clamped ----
        mosaic(x, y) = Halide::min(bayer(x, y) * scale * gain * wb(pos), 1.f);
        mirrored = Halide::BoundaryConditions::mirror_interior(mosaic, {{0, w}, {0, h}});

        // ---- 4: Malvar, He and Cutler 2004 ----
        auto m = [&](int dx, int dy) { return mirrored(x + dx, y + dy); };
        const Expr c = m(0, 0);
        const Expr h1 = m(-1, 0) + m(1, 0), v1 = m(0, -1) + m(0, 1);
        const Expr h2 = m(-2, 0) + m(2, 0), v2 = m(0, -2) + m(0, 2);
        const Expr diag = m(-1, -1) + m(1, -1) + m(-1, 1) + m(1, 1);
        const Expr gAtRb = (4.f * c + 2.f * (h1 + v1) - (h2 + v2)) * 0.125f;
        const Expr rowNeighbour = (5.f * c + 4.f * h1 - h2 + 0.5f * v2 - diag) * 0.125f;   // colour of the row neighbours
        const Expr colNeighbour = (5.f * c + 4.f * v1 - v2 + 0.5f * h2 - diag) * 0.125f;   // colour of the column neighbours
        const Expr opposite = (6.f * c + 2.f * diag - 1.5f * (h2 + v2)) * 0.125f;          // R at B, B at R

        const Expr site = colourAt(pos), rowColour = colourAt(pos ^ 1);
        const Expr isGreen = site == 1;
        // Camera R and B: at a green site from the row or column neighbours; at the other colour from the diagonal.
        const Expr r = select(site == 0, c, isGreen, select(rowColour == 0, rowNeighbour, colNeighbour), opposite);
        const Expr b = select(site == 2, c, isGreen, select(rowColour == 2, rowNeighbour, colNeighbour), opposite);
        const Expr gr = select(isGreen, c, gAtRb);
        cam(x, y) = Halide::Tuple(r, gr, b);

        // ---- 5: colour matrix, negatives clamped ----
        const Expr camR = cam(x, y)[0], camG = cam(x, y)[1], camB = cam(x, y)[2];
        rgb(x, y, ch) = Halide::max(0.f, ccm(3 * ch) * camR + ccm(3 * ch + 1) * camG + ccm(3 * ch + 2) * camB);
    }

    void schedule() {
        const int vw = vec;
        using Halide::TailStrategy;
        bayer.dim(0).set_min(0);
        bayer.dim(1).set_min(0);
        gains.dim(0).set_bounds(0, 4).dim(1).set_min(0).dim(2).set_min(0);
        wb.dim(0).set_bounds(0, 4);
        ccm.dim(0).set_bounds(0, 9);
        rgb.dim(2).set_bounds(0, 3);

        rgb.bound(ch, 0, 3)
            .reorder(x, ch, y)
            .split(y, yo, yi, strip, TailStrategy::GuardWithIf)
            .parallel(yo)
            .vectorize(x, vw, TailStrategy::GuardWithIf)
            .unroll(ch);
        cam.compute_at(rgb, yi).vectorize(x, vw, TailStrategy::GuardWithIf);
        mosaic.compute_at(rgb, yo).store_at(rgb, yo).vectorize(x, vw, TailStrategy::GuardWithIf);
    }

private:
    // CFA colour (0 R, 1 G, 2 B) at CFA position p for the cfa input.
    Expr colourAt(const Expr& p) {
        const Expr rPos = select(cfa == 0, 0, cfa == 1, 1, cfa == 2, 2, 3);   // position of R
        const Expr bPos = 3 - rPos;                                            // B is diagonal to R
        return select(p == rPos, 0, p == bPos, 2, 1);
    }

    Halide::Var x{"x"}, y{"y"}, ch{"c"}, yo{"yo"}, yi{"yi"};
    Halide::Func mosaic{"mosaic"}, mirrored{"mirrored"}, cam{"cam"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(FinishLinearGenerator, hl_finish_linear)
