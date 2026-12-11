// Sharpness stages of blur rescue (M4 spec 6.4).
//   hl_quad_grey_f32: g(u, v) = mean of the four raw values of quad (2u, 2v), each minus its CFA position's black.
//   hl_band_energy:   b = g - K * g, K the separable [1 4 6 4 1] / 16 blur, edges clamped. The driver sums b^2.
// Both run over (W / 2) x (H / 2) outputs chosen by the caller, rows in parallel strips, vectorised along u.
#include "Halide.h"

namespace {

class QuadGreyF32Generator : public Halide::Generator<QuadGreyF32Generator> {
public:
    Input<Buffer<uint16_t, 2>> bayer{"bayer"};
    Input<Buffer<float, 1>> black{"black"};          // 4, CFA position order p = 2 (y mod 2) + (x mod 2)
    Output<Buffer<float, 2>> grey{"grey"};

    void generate() {
        using Halide::cast;
        const Halide::Expr x = 2 * u, y = 2 * v;
        const Halide::Expr sum = (cast<float>(bayer(x, y)) - black(0)) + (cast<float>(bayer(x + 1, y)) - black(1)) +
                                 (cast<float>(bayer(x, y + 1)) - black(2)) + (cast<float>(bayer(x + 1, y + 1)) - black(3));
        grey(u, v) = sum * 0.25f;
    }

    void schedule() {
        grey.split(v, vo, vi, 16, Halide::TailStrategy::GuardWithIf)
            .parallel(vo)
            .vectorize(u, natural_vector_size<float>(), Halide::TailStrategy::GuardWithIf);
    }

private:
    Halide::Var u{"u"}, v{"v"}, vo{"vo"}, vi{"vi"};
};

class BandEnergyGenerator : public Halide::Generator<BandEnergyGenerator> {
public:
    Input<Buffer<float, 2>> grey{"grey"};
    Output<Buffer<float, 2>> band{"band"};

    void generate() {
        clamped = Halide::BoundaryConditions::repeat_edge(grey);
        blurX(u, v) = ((clamped(u - 2, v) + clamped(u + 2, v)) + 4.f * (clamped(u - 1, v) + clamped(u + 1, v)) +
                       6.f * clamped(u, v)) * (1.f / 16.f);
        blurY(u, v) = ((blurX(u, v - 2) + blurX(u, v + 2)) + 4.f * (blurX(u, v - 1) + blurX(u, v + 1)) +
                       6.f * blurX(u, v)) * (1.f / 16.f);
        band(u, v) = grey(u, v) - blurY(u, v);
    }

    void schedule() {
        const int vec = natural_vector_size<float>();
        band.split(v, vo, vi, 32, Halide::TailStrategy::GuardWithIf)
            .parallel(vo)
            .vectorize(u, vec, Halide::TailStrategy::GuardWithIf);
        blurX.compute_at(band, vo).vectorize(u, vec, Halide::TailStrategy::GuardWithIf);
    }

private:
    Halide::Var u{"u"}, v{"v"}, vo{"vo"}, vi{"vi"};
    Halide::Func clamped{"clamped"}, blurX{"blurX"}, blurY{"blurY"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(QuadGreyF32Generator, hl_quad_grey_f32)
HALIDE_REGISTER_GENERATOR(BandEnergyGenerator, hl_band_energy)
