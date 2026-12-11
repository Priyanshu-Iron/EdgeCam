// Tile search of the hierarchical alignment (spec section 6.4), one level per call.
//
// Tile (tx, ty) covers [stride * tx + origin, + tile) x [stride * ty + origin, + tile) of ref; samples of both images
// outside them are clamped to the edge. Its start is s = init(tx, ty, :); every displacement d in [-radius, radius]^2
// is scored with
//   D(d) = sum over the tile of |ref(u) - alt(u + s + d)|      (l1 = true, generator hl_align_l1, tile 16)
//   D(d) = sum over the tile of (ref(u) - alt(u + s + d))^2    (l1 = false, generator hl_align_l2, tile 8)
// and the best d is the lowest D, then the smallest |dx| + |dy|, then the smallest dy, then the smallest dx.
// offsets(tx, ty, :) = s + d (int16, grey pixels of this level); distance(tx, ty) = D / tile^2 (mean per pixel);
// sum(tx, ty) = D exactly (uint64), so the driver can compare candidates without float rounding.
//
// The order is exact and deterministic: D is an integer (uint32 for L1, at most 256 * 65535; uint64 for L2, at most
// 64 * 65535^2) and the search keeps the minimum of the integer key D * 1024 + k(d), where
// k(d) = 81 (|dx| + |dy|) + 9 (dy + 4) + (dx + 4) < 729 orders the ties (|d| <= 4).
#include "Halide.h"

namespace {

using Halide::cast;
using Halide::Expr;

class AlignGenerator : public Halide::Generator<AlignGenerator> {
public:
    GeneratorParam<int> tile{"tile", 8};
    GeneratorParam<bool> l1{"l1", false};

    Input<Buffer<uint16_t, 2>> ref{"ref"};
    Input<Buffer<uint16_t, 2>> alt{"alt"};
    Input<Buffer<int16_t, 3>> init{"init"};      // tilesX x tilesY x 2: start offset (x, y)
    Input<int> radius{"radius", 0, 0, 4};
    Input<int> stride{"stride", 8};
    Input<int> origin{"origin", 0};              // 0 at L1 to L3, -8 at L0
    Output<Buffer<int16_t, 3>> offsets{"offsets"};
    Output<Buffer<float, 2>> distance{"distance"};
    Output<Buffer<uint64_t, 2>> sum{"sum"};

    void generate() {
        const int t = tile;
        refc = Halide::BoundaryConditions::repeat_edge(ref);
        altc = Halide::BoundaryConditions::repeat_edge(alt);

        const Expr sx = cast<int>(init(tx, ty, 0)), sy = cast<int>(init(tx, ty, 1));
        const Expr ox = stride * tx + origin, oy = stride * ty + origin;
        p = Halide::RDom(0, t, 0, t, "p");
        const Expr diff = Halide::absd(refc(ox + p.x, oy + p.y), altc(ox + sx + dx + p.x, oy + sy + dy + p.y));
        if (l1) {
            dist(dx, dy, tx, ty) = cast<uint32_t>(0);
            dist(dx, dy, tx, ty) += cast<uint32_t>(diff);
        } else {
            const Expr d32 = cast<uint32_t>(diff);
            dist(dx, dy, tx, ty) = cast<uint64_t>(0);
            dist(dx, dy, tx, ty) += cast<uint64_t>(d32 * d32);
        }

        s = Halide::RDom(-radius, 2 * radius + 1, -radius, 2 * radius + 1, "s");
        const Expr order = cast<uint64_t>((Halide::abs(s.x) + Halide::abs(s.y)) * 81 + (s.y + 4) * 9 + (s.x + 4));
        best(tx, ty) = cast<uint64_t>(Halide::UInt(64).max());
        best(tx, ty) = Halide::min(best(tx, ty), (cast<uint64_t>(dist(s.x, s.y, tx, ty)) << 10) + order);

        const Expr k = cast<int>(best(tx, ty) & 1023);
        const Expr bx = k % 9 - 4, by = (k / 9) % 9 - 4;
        offsets(tx, ty, c) = cast<int16_t>(Halide::select(c == 0, sx + bx, sy + by));
        distance(tx, ty) = cast<float>(cast<double>(best(tx, ty) >> 10) / Halide::Expr(double(t * t)));
        sum(tx, ty) = best(tx, ty) >> 10;
    }

    void schedule() {
        const int vec = 8;
        // Tile rows in parallel. Per row, the distances of every displacement are computed for the whole row with
        // the tiles across the vector lanes; the search then reduces them, also vectorised over the tiles.
        best.compute_root().parallel(ty).vectorize(tx, vec, Halide::TailStrategy::GuardWithIf);
        best.update().reorder(tx, s.x, s.y, ty).parallel(ty).vectorize(tx, vec, Halide::TailStrategy::GuardWithIf);
        dist.compute_at(best, ty).vectorize(tx, vec, Halide::TailStrategy::GuardWithIf);
        dist.update().reorder(tx, p.x, p.y, dx, dy).vectorize(tx, vec, Halide::TailStrategy::GuardWithIf);
        offsets.bound(c, 0, 2).reorder(c, tx, ty).unroll(c).parallel(ty);
        distance.parallel(ty);
        sum.parallel(ty);
    }

private:
    Halide::Var tx{"tx"}, ty{"ty"}, dx{"dx"}, dy{"dy"}, c{"c"};
    Halide::Func refc{"refc"}, altc{"altc"}, dist{"dist"}, best{"best"};
    Halide::RDom p, s;   // tile pixels, displacements (set in generate(): the extents depend on the inputs)
};

}  // namespace

HALIDE_REGISTER_GENERATOR(AlignGenerator, edgecam_align)
HALIDE_REGISTER_GENERATOR_ALIAS(hl_align_l2, edgecam_align, {{"tile", "8"}, {"l1", "false"}})
HALIDE_REGISTER_GENERATOR_ALIAS(hl_align_l1, edgecam_align, {{"tile", "16"}, {"l1", "true"}})
