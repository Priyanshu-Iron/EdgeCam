// Night finish (M4 section 6.7). Keep luminance sharp and filter only colour differences.
#include "Halide.h"

namespace {
using namespace Halide;

class NightAdjust : public Generator<NightAdjust> {
public:
    Input<Buffer<float, 3>> rgb{"rgb"};
    Input<float> gain{"gain"}, floorLevel{"floor_level"}, satMin{"sat_min"}, knee{"knee"};
    Input<Buffer<float, 1>> taps{"taps"};
    Output<Buffer<float, 3>> out{"out"};

    void generate() {
        Func adjusted, chroma;
        Func edge = BoundaryConditions::repeat_edge(rgb);
        adjusted(x, y, c) = max(gain * edge(x, y, c) - floorLevel, 0.f) / (1.f - floorLevel);
        luma(x, y) = 0.2126f * adjusted(x, y, 0) + 0.7152f * adjusted(x, y, 1) + 0.0722f * adjusted(x, y, 2);
        chroma(x, y, c) = adjusted(x, y, c) - luma(x, y);

        Expr n = taps.dim(0).extent();
        k = RDom(0, n);
        Expr offset = k.x - n / 2;
        horizontal(x, y, c) = 0.f;
        horizontal(x, y, c) += taps(k.x) * chroma(x + offset, y, c);
        vertical(x, y, c) = 0.f;
        vertical(x, y, c) += taps(k.x) * horizontal(x, y + offset, c);

        Expr u = clamp(luma(x, y) / knee, 0.f, 1.f);
        Expr saturation = satMin + (1.f - satMin) * u * u * (3.f - 2.f * u);
        out(x, y, c) = max(luma(x, y) + saturation * vertical(x, y, c), 0.f);
    }

    void schedule() {
        rgb.dim(2).set_bounds(0, 3);
        out.dim(2).set_bounds(0, 3);
        out.split(y, yo, yi, 32, TailStrategy::GuardWithIf).reorder(x, yi, c, yo)
            .parallel(yo).vectorize(x, 8, TailStrategy::GuardWithIf);
        luma.compute_at(out, yo).vectorize(x, 8, TailStrategy::GuardWithIf);
        horizontal.compute_at(out, c).vectorize(x, 8, TailStrategy::GuardWithIf);
        horizontal.update().reorder(x, k.x, y, c).vectorize(x, 8, TailStrategy::GuardWithIf);
        vertical.compute_at(out, yi).vectorize(x, 8, TailStrategy::GuardWithIf);
        vertical.update().reorder(x, k.x, y, c).vectorize(x, 8, TailStrategy::GuardWithIf);
    }

private:
    Var x{"x"}, y{"y"}, c{"c"}, yo{"yo"}, yi{"yi"};
    Func luma{"luma"}, horizontal{"horizontal"}, vertical{"vertical"};
    RDom k;
};
}  // namespace

HALIDE_REGISTER_GENERATOR(NightAdjust, hl_night_adjust)
