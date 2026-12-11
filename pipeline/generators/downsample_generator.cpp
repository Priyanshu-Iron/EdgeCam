// hl_downsample2: blur with the separable [1 4 6 4 1] / 16 kernel and decimate by 2 (spec section 6.4),
// edges clamped:
//   out(u, v) = (sum_{i,j} k_i k_j in(clamp(2u + i - 2), clamp(2v + j - 2)) + 128) >> 8,  k = {1, 4, 6, 4, 1}
// Accumulated in uint32 (at most 256 * 65535), rounded once at the end, so the separable form is exact.
// Output size ceil(w / 2) x ceil(h / 2), chosen by the caller.
#include "Halide.h"

namespace {

class Downsample2Generator : public Halide::Generator<Downsample2Generator> {
public:
    Input<Buffer<uint16_t, 2>> in{"in"};
    Output<Buffer<uint16_t, 2>> out{"out"};

    void generate() {
        using Halide::cast;
        clamped = Halide::BoundaryConditions::repeat_edge(in);
        // Horizontal pass at output resolution in x, input resolution in y.
        const Halide::Expr x = 2 * u;
        rows(u, y) = cast<uint32_t>(clamped(x - 2, y)) + 4 * cast<uint32_t>(clamped(x - 1, y)) +
                     6 * cast<uint32_t>(clamped(x, y)) + 4 * cast<uint32_t>(clamped(x + 1, y)) +
                     cast<uint32_t>(clamped(x + 2, y));
        const Halide::Expr yy = 2 * v;
        const Halide::Expr sum = rows(u, yy - 2) + 4 * rows(u, yy - 1) + 6 * rows(u, yy) + 4 * rows(u, yy + 1) +
                                 rows(u, yy + 2);
        out(u, v) = cast<uint16_t>((sum + 128) >> 8);
    }

    void schedule() {
        const int vec = natural_vector_size<uint32_t>();
        // Strips of 16 output rows in parallel; each strip computes its 2 * 16 + 3 rows of the horizontal pass.
        out.split(v, vo, vi, 16, Halide::TailStrategy::GuardWithIf)
            .parallel(vo)
            .vectorize(u, vec, Halide::TailStrategy::GuardWithIf);
        rows.compute_at(out, vo).vectorize(u, vec, Halide::TailStrategy::GuardWithIf);
    }

private:
    Halide::Var u{"u"}, v{"v"}, y{"y"}, vo{"vo"}, vi{"vi"};
    Halide::Func clamped{"clamped"}, rows{"rows"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(Downsample2Generator, hl_downsample2)
