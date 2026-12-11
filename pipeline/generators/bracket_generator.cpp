// hl_bracket_fuse: inverse-variance fusion of an aligned long frame into the merged base frames (M3 spec 6.3 step 6.4;
// Hasinoff, Durand and Freeman 2010; Granados et al. 2010).
//
// Pixel (x, y), CFA position p = 2 (y mod 2) + (x mod 2), quad (u, v) = (x / 2, y / 2). The quad's offset o is that of
// L0 tile (round(u / 8), round(v / 8)) (the tile whose centre 8i is nearest; round half up), clamped to the grid; the long
// frame is read at quad (clamp(u + o_x), clamp(v + o_y)) (clamped per quad, so the CFA phase is kept at the edges):
//   l   = long(2 lu + x mod 2, 2 lv + y mod 2) - longBlack_p,  m = merged(x, y)
//   ls  = l / ratio,  v_l = (a_l,p max(l, 0) + b_l,p) / ratio^2,  v_m = (a_b,p max(m, 0) + b_b,p) / baseFrames
//   clipped quad: any of its four long raw values >= clipLevel
//   d_q = mean over the quad of (ls - m),  v_q = mean(v_l + v_m) / 4
//   over the 3x3 quads centred on (u, v), indices clamped: D = mean d_q, V = mean v_q / 9, z = |D| / sqrt(V)
//   c   = 1 for z <= motionSigma, 0 for z >= 2 motionSigma, linear between (clamp(2 - z / motionSigma, 0, 1))
//   w   = 0 on a clipped quad, else c v_m / (v_l + v_m)   (= c (1 / v_l) / (1 / v_l + 1 / v_m))
//   fused = (1 - w) m + w ls
// Noise buffers hold a[0..3], then b[p] + dark[p].
//
// weightStats(k, v) (3 x H / 2), per quad row v: k = 0 the pixels of rows 2v and 2v + 1 with w > 0.5, k = 1 the clipped
// quads, k = 2 the unclipped quads with c < 1. A reduction, so no weight plane is stored (M3 preflight P2).
//
// Schedule: fused in strips of 32 rows in parallel, vectorised over x; per strip the quad sums, their horizontal 3-sums
// and the confidences are computed once per quad row (plus one halo row each side) and reused by both pixel rows and the
// 3x3 window. weightStats uses its own copy of that graph, per chunk of 16 quad rows in parallel.
#include "Halide.h"

namespace {

using Halide::cast;
using Halide::Expr;
using Halide::Func;
using Halide::select;
using Halide::Tuple;
using Halide::Var;

class BracketFuseGenerator : public Halide::Generator<BracketFuseGenerator> {
public:
    GeneratorParam<int> vec{"vec", 8};

    Input<Buffer<float, 2>> merged{"merged"};          // W x H, DN above the reference black
    Input<Buffer<uint16_t, 2>> longRaw{"longRaw"};     // W x H raw DN
    Input<Buffer<int16_t, 3>> offsets{"offsets"};      // tilesX x tilesY x 2, grey pixels
    Input<Buffer<float, 1>> longBlack{"longBlack"};    // 4
    Input<Buffer<float, 1>> baseNoise{"baseNoise"};    // 8
    Input<Buffer<float, 1>> longNoise{"longNoise"};    // 8
    Input<float> ratio{"ratio", 4.f};
    Input<int> baseFrames{"baseFrames", 1};
    Input<float> clipLevel{"clipLevel", 65535.f};      // raw DN
    Input<float> motionSigma{"motionSigma", 3.f};
    Output<Buffer<float, 2>> fused{"fused"};           // W x H
    Output<Buffer<int32_t, 2>> weightStats{"weightStats"};   // 3 x H / 2

    // One copy of the per-quad graph (fusion and statistics each schedule their own).
    struct Graph {
        Func quad, hsum, conf;
    };

    // Per-pixel terms of quad (uc, vc) (already clamped) at position (dx, dy) in the quad.
    struct Pixel {
        Expr lraw, m, ls, vl, vm;
    };

    Expr qw() const { return merged.dim(0).extent() / 2; }
    Expr qh() const { return merged.dim(1).extent() / 2; }

    Pixel pixel(const Expr& uc, const Expr& vc, const Expr& dx, const Expr& dy) const {
        const Expr ti = Halide::clamp((uc + 4) / 8, 0, offsets.dim(0).extent() - 1);
        const Expr tj = Halide::clamp((vc + 4) / 8, 0, offsets.dim(1).extent() - 1);
        const Expr lu = Halide::clamp(uc + cast<int>(offsets(ti, tj, 0)), 0, qw() - 1);
        const Expr lv = Halide::clamp(vc + cast<int>(offsets(ti, tj, 1)), 0, qh() - 1);
        const Expr p = 2 * dy + dx;
        Pixel px;
        px.lraw = longRaw(2 * lu + dx, 2 * lv + dy);
        const Expr l = cast<float>(px.lraw) - longBlack(p);
        px.m = merged(2 * uc + dx, 2 * vc + dy);
        const Expr invR = 1.f / ratio;
        px.ls = l * invR;
        px.vl = (longNoise(p) * Halide::max(l, 0.f) + longNoise(4 + p)) * (invR * invR);
        px.vm = (baseNoise(p) * Halide::max(px.m, 0.f) + baseNoise(4 + p)) / cast<float>(baseFrames);
        return px;
    }

    // Long weight of a pixel given its quad's confidence and clip flag.
    static Expr weightOf(const Pixel& px, const Expr& c, const Expr& clipped) {
        const Expr den = px.vl + px.vm;
        return select(clipped || !(den > 0.f), 0.f, c * px.vm / den);
    }

    Graph buildGraph(const std::string& suffix) const {
        Graph g{Func("quad" + suffix), Func("hsum" + suffix), Func("conf" + suffix)};
        const Expr uc = Halide::clamp(u, 0, qw() - 1), vc = Halide::clamp(v, 0, qh() - 1);
        Expr d = 0.f, var = 0.f, maxRaw = cast<uint16_t>(0);
        for (int dy = 0; dy < 2; ++dy)
            for (int dx = 0; dx < 2; ++dx) {
                const Pixel px = pixel(uc, vc, dx, dy);
                d += px.ls - px.m;
                var += px.vl + px.vm;
                maxRaw = Halide::max(maxRaw, px.lraw);
            }
        // (d_q, v_q, clipped)
        g.quad(u, v) = Tuple(d * 0.25f, var * (1.f / 16.f), select(cast<float>(maxRaw) >= clipLevel, 1.f, 0.f));
        // Indices clamped through quad's own clamp: quad(-1, v) is quad(0, v).
        g.hsum(u, v) = Tuple(g.quad(u - 1, v)[0] + g.quad(u, v)[0] + g.quad(u + 1, v)[0],
                             g.quad(u - 1, v)[1] + g.quad(u, v)[1] + g.quad(u + 1, v)[1]);
        const Expr dSum = g.hsum(u, v - 1)[0] + g.hsum(u, v)[0] + g.hsum(u, v + 1)[0];
        const Expr vSum = g.hsum(u, v - 1)[1] + g.hsum(u, v)[1] + g.hsum(u, v + 1)[1];
        const Expr D = dSum * (1.f / 9.f), V = vSum * (1.f / 81.f);
        const Expr z = Halide::abs(D) / Halide::sqrt(V);
        const Expr c = select(V > 0.f, Halide::clamp(2.f - z / motionSigma, 0.f, 1.f), select(D == 0.f, 1.f, 0.f));
        // (c, clipped)
        g.conf(u, v) = Tuple(c, g.quad(u, v)[2]);
        return g;
    }

    void generate() {
        fg = buildGraph("");
        {
            const Expr uq = x / 2, vq = y / 2;
            const Pixel px = pixel(Halide::clamp(uq, 0, qw() - 1), Halide::clamp(vq, 0, qh() - 1), x % 2, y % 2);
            const Expr w = weightOf(px, fg.conf(uq, vq)[0], fg.conf(uq, vq)[1] > 0.5f);
            fused(x, y) = (1.f - w) * px.m + w * px.ls;
        }

        sg = buildGraph("_stats");
        r = Halide::RDom(0, qw(), "stats_r");
        const Expr c = sg.conf(r, v)[0];
        const Expr clipped = sg.conf(r, v)[1] > 0.5f;
        const Expr vc = Halide::clamp(v, 0, qh() - 1);
        Expr heavy = 0;
        for (int dy = 0; dy < 2; ++dy)
            for (int dx = 0; dx < 2; ++dx) heavy += select(weightOf(pixel(r, vc, dx, dy), c, clipped) > 0.5f, 1, 0);
        statsSum(v) = Tuple(0, 0, 0);
        statsSum(v) = Tuple(statsSum(v)[0] + heavy, statsSum(v)[1] + select(clipped, 1, 0),
                            statsSum(v)[2] + select(!clipped && c < 1.f, 1, 0));
        weightStats(k, v) = select(k == 0, statsSum(v)[0], k == 1, statsSum(v)[1], statsSum(v)[2]);
    }

    void schedule() {
        using Halide::TailStrategy;
        const int vw = vec;
        offsets.dim(2).set_extent(2);
        longBlack.dim(0).set_extent(4);
        baseNoise.dim(0).set_extent(8);
        longNoise.dim(0).set_extent(8);
        weightStats.dim(0).set_bounds(0, 3);

        Var yo("yo"), yi("yi");
        fused.split(y, yo, yi, 32, TailStrategy::GuardWithIf).parallel(yo).vectorize(x, vw, TailStrategy::GuardWithIf);
        fg.conf.compute_at(fused, yo).vectorize(u, vw, TailStrategy::GuardWithIf);
        fg.hsum.compute_at(fused, yo).vectorize(u, vw, TailStrategy::GuardWithIf);
        fg.quad.compute_at(fused, yo).vectorize(u, vw, TailStrategy::GuardWithIf);

        Var vo("vo"), vi("vi");
        weightStats.reorder(k, v).split(v, vo, vi, 16, TailStrategy::GuardWithIf).parallel(vo);
        statsSum.compute_at(weightStats, vi);
        sg.conf.compute_at(weightStats, vo).vectorize(u, vw, TailStrategy::GuardWithIf);
        sg.hsum.compute_at(weightStats, vo).vectorize(u, vw, TailStrategy::GuardWithIf);
        sg.quad.compute_at(weightStats, vo).vectorize(u, vw, TailStrategy::GuardWithIf);
    }

private:
    Var x{"x"}, y{"y"}, u{"u"}, v{"v"}, k{"k"};
    Graph fg, sg;
    Func statsSum{"stats_sum"};
    Halide::RDom r;
};

}  // namespace

HALIDE_REGISTER_GENERATOR(BracketFuseGenerator, hl_bracket_fuse)
