// Robust frequency-domain merge (spec section 6.5) on the four CFA planes of a frame-major burst.
//
// Plane p (CFA position order: p = 2 (y mod 2) + (x mod 2)) is plane(px, py) = frames(2 px + p mod 2, 2 py + p / 2).
// Merge tile (tx, ty) of plane p covers plane pixels [8 tx - 8, 8 tx + 8) x [8 ty - 8, 8 ty + 8). For frame n:
//   patch_n(u, v)  = plane_n(clamp(8 tx - 8 + o_x + u), clamp(8 ty - 8 + o_y + v)) - black(p, n),  u, v = 0..15
//                    (o = offsets(tx, ty, :, n) in plane pixels, clamped to the offsets grid; o = 0 for refIndex)
//   m_n            = plain mean of patch_n (M1 spec 6.5's tile-mean removal, so noise shape bins mean the same here)
//   T_n            = DFT(w(u) w(v) (patch_n - m_n))
//   s              = max(0, sum w w patch_ref / 64)      (windowed mean of the reference patch)
//   sigma^2        = noise[p] s + noise[4 + p]           (a_p s + b_p + dark_p)
//   N(k)           = 36 sigma^2 shape[j(k)],             j(k) the radial bin of M1 spec 6.5
//   D_n = T_ref - T_n, A_n = |D_n|^2 / (|D_n|^2 + c_n N(k)) (0 when both are 0), M = (1 / F) sum_n (T_n + A_n D_n)
//   tile means likewise: d_n = m_ref - m_n, a_n = d_n^2 / (d_n^2 + c_n sigma^2 shape[0] / 256), m = (1 / F) sum_n (m_n + a_n d_n)
//   M'             = M (1 - q / (|M|^2 + q)),  q = k_s (|k| / 8) N(k) / F   (M' = M when q = 0)
//   out(u, v)      = Re IDFT(M') / 256 + w(u) w(v) m
// with c_n = frameStrength(n) (M4 spec 6.5: the driver fills temporalStrength x w_n; the reference's entry is unused, as
// D_ref = 0 gives A_ref = 0; both shrinkages use it, ruling N2), k_s = spatialStrength, F = frameCount, |k| the signed frequency's length. The windows sum
// to 1 at stride 8, so merged plane pixel (px, py) is the sum of the four tiles holding it (overlap-add).
//
// Schedule: output rows in strips of 16 (one tile row of planes), strips in chunks processed in parallel. Each tile's
// spectra (all frames, all planes) live only while that tile is computed; the merged tiles of a chunk are kept for one
// tile row (sliding window), so each tile is computed once per chunk plus one row at the chunk's start.
#include "Halide.h"
#include "dft16.h"

namespace {

using Halide::cast;
using Halide::Expr;
using Halide::select;
using Halide::Tuple;

class MergeGenerator : public Halide::Generator<MergeGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};
    GeneratorParam<int> chunkStrips{"chunk_strips", 8};

    Input<Buffer<uint16_t, 3>> frames{"frames"};      // x, y, n
    Input<Buffer<int16_t, 4>> offsets{"offsets"};     // tx, ty, 2, n (plane pixels)
    Input<Buffer<float, 2>> black{"black"};           // 4, n
    Input<Buffer<float, 1>> noise{"noise"};           // a[0..3], b[p] + dark[p]
    Input<Buffer<float, 1>> shape{"shape"};           // 8
    Input<int> refIndex{"refIndex"};
    Input<int> frameCount{"frameCount", 1};
    Input<Buffer<float, 1>> frameStrength{"frameStrength"};   // n: temporalStrength x w_n (M4)
    Input<float> spatialStrength{"spatialStrength", 1.f};
    Output<Buffer<float, 2>> merged{"merged"};        // W x H, DN above black

    void generate() {
        const Expr pw = frames.dim(0).extent() / 2, ph = frames.dim(1).extent() / 2;
        const Expr otx = offsets.dim(0).extent(), oty = offsets.dim(1).extent();

        // ---- Patches ----
        const Expr isRef = n == refIndex;
        const Expr ctx = Halide::clamp(tx, 0, otx - 1), cty = Halide::clamp(ty, 0, oty - 1);
        const Expr ox = select(isRef, 0, cast<int>(offsets(ctx, cty, 0, n)));
        const Expr oy = select(isRef, 0, cast<int>(offsets(ctx, cty, 1, n)));
        const Expr px = Halide::clamp(8 * tx - 8 + ox + u, 0, pw - 1);
        const Expr py = Halide::clamp(8 * ty - 8 + oy + v, 0, ph - 1);
        patch(u, v, p, n, tx, ty) = cast<float>(frames(2 * px + p % 2, 2 * py + p / 2, n)) - black(p, n);

        const std::vector<Halide::Var> perFrame{p, n, tx, ty}, perTile{p, tx, ty};
        prep = dft.prepare(patch, perFrame, u, v, "merge");
        fwd = dft.forward(prep.prepared, perFrame, v, kx, ky, "merge_fwd");

        // ---- Noise ----
        Halide::RDom r(0, 16, 0, 16, "sig_r");
        sigSum(p, tx, ty) = 0.f;
        sigSum(p, tx, ty) += dft.win(r.x) * dft.win(r.y) * patch(r.x, r.y, p, refIndex, tx, ty);
        variance(p, tx, ty) = noise(p) * Halide::max(0.f, sigSum(p, tx, ty) * (1.f / 64.f)) + noise(4 + p);

        const Expr sx = select(kx >= 8, kx - 16, kx), sy = select(ky >= 8, ky - 16, ky);
        const Expr r2 = sx * sx + sy * sy;
        Expr bin = 0;
        for (int t = 1; t <= 7; ++t) bin += select(r2 >= 2 * t * t, 1, 0);
        noiseK(kx, ky, p, tx, ty) = 36.f * variance(p, tx, ty) * shape(bin);

        // ---- Temporal ----
        rn = Halide::RDom(0, frameCount, "rn");
        const Expr c = frameStrength(rn);
        const Expr tre = fwd.spec(kx, ky, p, refIndex, tx, ty)[0], tim = fwd.spec(kx, ky, p, refIndex, tx, ty)[1];
        const Expr nre = fwd.spec(kx, ky, p, rn, tx, ty)[0], nim = fwd.spec(kx, ky, p, rn, tx, ty)[1];
        const Expr dre = tre - nre, dim = tim - nim, d2 = dre * dre + dim * dim;
        // strict_float keeps c_n x N(k) a separate multiply: with c varying over rn Halide would otherwise contract it
        // into an FMA with d2, and weights of 1 would no longer give M2's output bit for bit (spec 6.5, Task 5 review I1).
        const Expr den = d2 + Halide::strict_float(c * noiseK(kx, ky, p, tx, ty));
        const Expr a = select(den > 0.f, d2 / den, 0.f);
        msum(kx, ky, p, tx, ty) = Tuple(0.f, 0.f);
        msum(kx, ky, p, tx, ty) = Tuple(msum(kx, ky, p, tx, ty)[0] + nre + a * dre, msum(kx, ky, p, tx, ty)[1] + nim + a * dim);

        const Expr mref = prep.mean(p, refIndex, tx, ty), mn = prep.mean(p, rn, tx, ty);
        const Expr dm = mref - mn, dm2 = dm * dm;
        const Expr mden = dm2 + Halide::strict_float(c * variance(p, tx, ty) * shape(0) * (1.f / 256.f));
        const Expr am = select(mden > 0.f, dm2 / mden, 0.f);
        meanSum(p, tx, ty) = 0.f;
        meanSum(p, tx, ty) += mn + am * dm;

        // ---- Spatial ----
        const Expr inv = 1.f / cast<float>(frameCount);
        const Expr mre = msum(kx, ky, p, tx, ty)[0] * inv, mim = msum(kx, ky, p, tx, ty)[1] * inv;
        const Expr q = spatialStrength * (Halide::sqrt(cast<float>(r2)) * (1.f / 8.f)) * noiseK(kx, ky, p, tx, ty) * inv;
        const Expr sden = mre * mre + mim * mim + q;
        const Expr g = select(sden > 0.f, 1.f - q / sden, 1.f);
        shrunk(kx, ky, p, tx, ty) = Tuple(mre * g, mim * g);

        // ---- Back to pixels ----
        invT = dft.inverseReal(shrunk, perTile, u, v, kx, "merge_inv");
        tileOut(u, v, p, tx, ty) = invT.real(u, v, p, tx, ty) * (1.f / 256.f) +
                                   dft.win(u) * dft.win(v) * meanSum(p, tx, ty) * inv;

        const Expr xp = x / 2, yp = y / 2, pp = (y % 2) * 2 + x % 2;
        const Expr i0 = xp / 8, j0 = yp / 8, u0 = xp % 8, v0 = yp % 8;
        merged(x, y) = tileOut(u0 + 8, v0 + 8, pp, i0, j0) + tileOut(u0, v0 + 8, pp, i0 + 1, j0) +
                       tileOut(u0 + 8, v0, pp, i0, j0 + 1) + tileOut(u0, v0, pp, i0 + 1, j0 + 1);
    }

    void schedule() {
        const int vw = vec;
        using Halide::TailStrategy;
        offsets.dim(2).set_extent(2);
        black.dim(0).set_extent(4);
        noise.dim(0).set_extent(8);
        shape.dim(0).set_extent(8);
        dft.scheduleTables();

        Halide::Var yo("yo"), yi("yi"), yc("yc"), ys("ys");
        merged.split(y, yo, yi, 16, TailStrategy::GuardWithIf)
            .split(yo, yc, ys, chunkStrips, TailStrategy::GuardWithIf)
            .parallel(yc)
            .vectorize(x, vw, TailStrategy::GuardWithIf);

        // One merged tile row per strip, kept across the strips of a chunk.
        tileOut.store_at(merged, yc).compute_at(merged, ys).vectorize(u, vw);
        // Per tile, every plane and frame.
        invT.real.compute_at(tileOut, tx).vectorize(u, vw);
        invT.real.update().reorder(u, invT.rkx, v, p).vectorize(u, vw);
        invT.cols.compute_at(tileOut, tx).vectorize(kx, vw);
        invT.cols.update().reorder(kx, invT.rky, v, p).vectorize(kx, vw);
        shrunk.compute_at(tileOut, tx).vectorize(kx, vw);
        msum.compute_at(tileOut, tx).vectorize(kx, vw);
        msum.update().reorder(kx, ky, rn, p).vectorize(kx, vw);
        noiseK.compute_at(tileOut, tx).vectorize(kx, vw);
        meanSum.compute_at(tileOut, tx);
        variance.compute_at(tileOut, tx);
        sigSum.compute_at(tileOut, tx);
        fwd.spec.compute_at(tileOut, tx).vectorize(kx, vw);
        fwd.spec.update().reorder(kx, ky, fwd.rv, p, n).vectorize(kx, vw);
        fwd.rows.compute_at(tileOut, tx).vectorize(kx, vw);
        fwd.rows.update().reorder(kx, v, fwd.ru, p, n).vectorize(kx, vw);
        prep.prepared.compute_at(tileOut, tx).vectorize(u, vw);
        prep.mean.compute_at(tileOut, tx);
    }

private:
    Halide::Var x{"x"}, y{"y"}, u{"u"}, v{"v"}, kx{"kx"}, ky{"ky"}, p{"p"}, n{"n"}, tx{"tx"}, ty{"ty"};
    edgecam_hl::Dft16 dft;
    edgecam_hl::Dft16::Prepared prep;
    edgecam_hl::Dft16::Forward fwd;
    edgecam_hl::Dft16::Inverse invT;
    Halide::Func patch{"patch"}, sigSum{"sig_sum"}, variance{"variance"}, noiseK{"noise_k"}, msum{"msum"},
        meanSum{"mean_sum"}, shrunk{"shrunk"}, tileOut{"tile_out"};
    Halide::RDom rn;
};

}  // namespace

HALIDE_REGISTER_GENERATOR(MergeGenerator, hl_merge)
