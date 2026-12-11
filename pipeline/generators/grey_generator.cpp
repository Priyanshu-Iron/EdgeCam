// hl_bayer_to_grey: the grey image of spec section 6, one pixel per Bayer quad.
//   grey(u, v) = (b(2u, 2v) + b(2u+1, 2v) + b(2u, 2v+1) + b(2u+1, 2v+1) + 2) >> 2
// Output size is (W / 2) x (H / 2), chosen by the caller; the sum is formed in uint32 (no overflow).
#include "Halide.h"

namespace {

class BayerToGreyGenerator : public Halide::Generator<BayerToGreyGenerator> {
public:
    Input<Buffer<uint16_t, 2>> bayer{"bayer"};
    Output<Buffer<uint16_t, 2>> grey{"grey"};

    void generate() {
        using Halide::cast;
        const Halide::Expr x = 2 * u, y = 2 * v;
        const Halide::Expr sum = cast<uint32_t>(bayer(x, y)) + cast<uint32_t>(bayer(x + 1, y)) +
                                 cast<uint32_t>(bayer(x, y + 1)) + cast<uint32_t>(bayer(x + 1, y + 1));
        grey(u, v) = cast<uint16_t>((sum + 2) >> 2);
    }

    void schedule() {
        // Rows in parallel strips, vectorised along u. GuardWithIf keeps tiny outputs (any size >= 1) valid.
        grey.split(v, vo, vi, 16, Halide::TailStrategy::GuardWithIf)
            .parallel(vo)
            .vectorize(u, natural_vector_size<uint16_t>(), Halide::TailStrategy::GuardWithIf);
    }

private:
    Halide::Var u{"u"}, v{"v"}, vo{"vo"}, vi{"vi"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(BayerToGreyGenerator, hl_bayer_to_grey)
