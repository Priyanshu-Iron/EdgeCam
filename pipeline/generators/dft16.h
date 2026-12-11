// The 16-point 2D DFT of the merge (spec 6.5, decision D9) and the merge's tile preparation, shared by hl_merge and the
// test generator hl_test_dft16 so the tests exercise the code the merge runs.
//
// Direct separable sums with twiddle tables built at generation time from the 16 values cos(2 pi i / 16) and
// sin(2 pi i / 16): C(a, b) = cos(2 pi ((a b) mod 16) / 16), S likewise. Frequencies are indexed k = 0..15, which is
// k mod 16 of the signed range -8..7.
//   forward:  T(kx, ky) = sum_{u, v} x(u, v) e^{-2 pi i (kx u + ky v) / 16}       (unnormalised)
//   inverse:  x(u, v)   = Re sum_{kx, ky} T(kx, ky) e^{+2 pi i (kx u + ky v) / 16}  (unnormalised: 256 x the input)
// Window: w(t) = 0.5 - 0.5 cos(2 pi (t + 0.5) / 16); w(t) + w(t + 8) = 1.
#pragma once

#include <cmath>
#include <string>
#include <vector>

#include "Halide.h"

namespace edgecam_hl {

struct Dft16 {
    Halide::Var a{"a"}, b{"b"};
    Halide::Func cosT{"dft_cos"}, sinT{"dft_sin"}, win{"dft_win"};

    Dft16() {
        double c16[16], s16[16];
        for (int i = 0; i < 16; ++i) {
            c16[i] = std::cos(2.0 * M_PI * i / 16.0);
            s16[i] = std::sin(2.0 * M_PI * i / 16.0);
        }
        Halide::Buffer<float> c(16, 16, "dft_cos_table"), s(16, 16, "dft_sin_table"), w(16, "dft_win_table");
        for (int j = 0; j < 16; ++j)
            for (int i = 0; i < 16; ++i) {
                c(i, j) = float(c16[(i * j) % 16]);
                s(i, j) = float(s16[(i * j) % 16]);
            }
        for (int t = 0; t < 16; ++t) w(t) = float(0.5 - 0.5 * std::cos(2.0 * M_PI * (t + 0.5) / 16.0));
        cosT(a, b) = c(a, b);
        sinT(a, b) = s(a, b);
        win(a) = w(a);
    }

    static std::vector<Halide::Expr> args(Halide::Expr p, Halide::Expr q, const std::vector<Halide::Var>& rest) {
        std::vector<Halide::Expr> out{p, q};
        out.insert(out.end(), rest.begin(), rest.end());
        return out;
    }
    static std::vector<Halide::Expr> args(Halide::Expr p, const std::vector<Halide::Var>& rest) {
        std::vector<Halide::Expr> out{p};
        out.insert(out.end(), rest.begin(), rest.end());
        return out;
    }

    /** Stages of a forward transform: rows(kx, v, rest...) = (re, im) of the DFT along x, spec(kx, ky, rest...) of
     *  the DFT along y. */
    struct Forward {
        Halide::Func rows, spec;
        Halide::RDom ru, rv;
    };

    /** x(u, v, rest...) real -> spectrum (kx, ky, rest...) as a Tuple (re, im). */
    Forward forward(Halide::Func x, const std::vector<Halide::Var>& rest, Halide::Var v, Halide::Var kx, Halide::Var ky,
                    const std::string& name) const {
        Forward f;
        f.rows = Halide::Func(name + "_rows");
        f.spec = Halide::Func(name + "_spec");
        f.ru = Halide::RDom(0, 16, name + "_ru");
        f.rv = Halide::RDom(0, 16, name + "_rv");
        // e^{-i t} = cos t - i sin t.
        const std::vector<Halide::Expr> row = args(kx, v, rest);
        f.rows(row) = Halide::Tuple(0.f, 0.f);
        const Halide::Expr xv = x(args(f.ru.x, v, rest));
        f.rows(row) = Halide::Tuple(f.rows(row)[0] + xv * cosT(kx, f.ru.x), f.rows(row)[1] - xv * sinT(kx, f.ru.x));
        // (re + i im)(C - i S) = re C + im S + i (im C - re S).
        const std::vector<Halide::Expr> out = args(kx, ky, rest);
        f.spec(out) = Halide::Tuple(0.f, 0.f);
        const std::vector<Halide::Expr> src = args(kx, f.rv.x, rest);
        const Halide::Expr re = f.rows(src)[0], im = f.rows(src)[1];
        const Halide::Expr c = cosT(ky, f.rv.x), s = sinT(ky, f.rv.x);
        f.spec(out) = Halide::Tuple(f.spec(out)[0] + re * c + im * s, f.spec(out)[1] + im * c - re * s);
        return f;
    }

    /** Stages of an inverse transform: cols(kx, v, rest...) = (re, im) after the inverse DFT along y, real(u, v,
     *  rest...) the real part after the inverse along x (unnormalised). */
    struct Inverse {
        Halide::Func cols, real;
        Halide::RDom rky, rkx;
    };

    /** spec(kx, ky, rest...) as (re, im) -> real part of the unnormalised inverse, (u, v, rest...). */
    Inverse inverseReal(Halide::Func spec, const std::vector<Halide::Var>& rest, Halide::Var u, Halide::Var v,
                        Halide::Var kx, const std::string& name) const {
        Inverse f;
        f.cols = Halide::Func(name + "_cols");
        f.real = Halide::Func(name + "_real");
        f.rky = Halide::RDom(0, 16, name + "_rky");
        f.rkx = Halide::RDom(0, 16, name + "_rkx");
        // (re + i im)(C + i S) = re C - im S + i (im C + re S).
        const std::vector<Halide::Expr> col = args(kx, v, rest);
        f.cols(col) = Halide::Tuple(0.f, 0.f);
        const std::vector<Halide::Expr> src = args(kx, f.rky.x, rest);
        const Halide::Expr re = spec(src)[0], im = spec(src)[1];
        const Halide::Expr c = cosT(f.rky.x, v), s = sinT(f.rky.x, v);
        f.cols(col) = Halide::Tuple(f.cols(col)[0] + re * c - im * s, f.cols(col)[1] + im * c + re * s);
        const std::vector<Halide::Expr> out = args(u, v, rest);
        f.real(out) = 0.f;
        const std::vector<Halide::Expr> csrc = args(f.rkx.x, v, rest);
        f.real(out) += f.cols(csrc)[0] * cosT(f.rkx.x, u) - f.cols(csrc)[1] * sinT(f.rkx.x, u);
        return f;
    }

    /** The merge's tile preparation (M1 spec 6.5, the noise shape's own): mean(rest...) = plain mean of the 16x16 patch,
     *  prepared(u, v, rest...) = w(u) w(v) (patch(u, v, rest...) - mean). */
    struct Prepared {
        Halide::Func mean, prepared;
        Halide::RDom r;
    };

    Prepared prepare(Halide::Func patch, const std::vector<Halide::Var>& rest, Halide::Var u, Halide::Var v,
                     const std::string& name) const {
        Prepared p;
        p.mean = Halide::Func(name + "_mean");
        p.prepared = Halide::Func(name + "_prepared");
        p.r = Halide::RDom(0, 16, 0, 16, name + "_r");
        const std::vector<Halide::Expr> m(rest.begin(), rest.end());
        p.mean(m) = 0.f;
        p.mean(m) += patch(args(p.r.x, p.r.y, rest));
        p.mean(m) = p.mean(m) * (1.f / 256.f);
        p.prepared(args(u, v, rest)) = win(u) * win(v) * (patch(args(u, v, rest)) - p.mean(m));
        return p;
    }

    /** Schedules the table Funcs once per pipeline. */
    void scheduleTables() {
        cosT.compute_root();
        sinT.compute_root();
        win.compute_root();
    }
};

}  // namespace edgecam_hl
