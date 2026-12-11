// Test-only: the merge's 16-point DFT (dft16.h) on 16x16 tiles.
//   roundtrip(u, v, t)      = inverse(forward(tiles)) / 256 (real part)
//   spectrum(kx, ky, c, t)  = forward(tiles), c = 0 real, 1 imaginary, unnormalised, k = 0..15 (k mod 16)
//   mergeSpectrum(...)      = forward of the merge's prepared tile: w(u) w(v) (tile - plain tile mean)
#include "Halide.h"
#include "dft16.h"

namespace {

class DftTestGenerator : public Halide::Generator<DftTestGenerator> {
public:
    Input<Buffer<float, 3>> tiles{"tiles"};
    Output<Buffer<float, 3>> roundtrip{"roundtrip"};
    Output<Buffer<float, 4>> spectrum{"spectrum"};
    Output<Buffer<float, 4>> mergeSpectrum{"mergeSpectrum"};

    void generate() {
        edgecam_hl::Dft16 dft;
        Halide::Func in("in");
        in(u, v, t) = tiles(u, v, t);
        const std::vector<Halide::Var> rest{t};
        edgecam_hl::Dft16::Forward fwd = dft.forward(in, rest, v, kx, ky, "fwd");
        edgecam_hl::Dft16::Inverse inv = dft.inverseReal(fwd.spec, rest, u, v, kx, "inv");
        roundtrip(u, v, t) = inv.real(u, v, t) * (1.f / 256.f);
        spectrum(kx, ky, c, t) = Halide::select(c == 0, fwd.spec(kx, ky, t)[0], fwd.spec(kx, ky, t)[1]);

        edgecam_hl::Dft16::Prepared prep = dft.prepare(in, rest, u, v, "prep");
        edgecam_hl::Dft16::Forward mfwd = dft.forward(prep.prepared, rest, v, kx, ky, "mfwd");
        mergeSpectrum(kx, ky, c, t) = Halide::select(c == 0, mfwd.spec(kx, ky, t)[0], mfwd.spec(kx, ky, t)[1]);

        dft.scheduleTables();
        for (Halide::Func f : {fwd.rows, fwd.spec, mfwd.rows, mfwd.spec, inv.cols, inv.real, prep.mean, prep.prepared}) f.compute_root();
        roundtrip.dim(0).set_extent(16).dim(1).set_extent(16);
        for (auto* o : {&spectrum, &mergeSpectrum}) (*o).dim(0).set_extent(16).dim(1).set_extent(16).dim(2).set_extent(2);
        tiles.dim(0).set_extent(16).dim(1).set_extent(16);
    }

private:
    Halide::Var u{"u"}, v{"v"}, kx{"kx"}, ky{"ky"}, c{"c"}, t{"t"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(DftTestGenerator, hl_test_dft16)
