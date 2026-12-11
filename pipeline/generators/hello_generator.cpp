// hl_hello: toolchain smoke generator, out(x, y) = in(x, y) + 1. Test only.
#include "Halide.h"

namespace {

class HelloGenerator : public Halide::Generator<HelloGenerator> {
public:
    Input<Buffer<uint16_t, 2>> in{"in"};
    Output<Buffer<uint16_t, 2>> out{"out"};

    void generate() {
        out(x, y) = in(x, y) + 1;
    }

    void schedule() {
        out.vectorize(x, natural_vector_size<uint16_t>(), TailStrategy::GuardWithIf);
    }

private:
    Halide::Var x{"x"}, y{"y"};
};

}  // namespace

HALIDE_REGISTER_GENERATOR(HelloGenerator, hl_hello)
