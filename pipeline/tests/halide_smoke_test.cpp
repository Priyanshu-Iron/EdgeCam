// Smoke test for the Halide toolchain: the AOT-compiled hl_hello generator (out = in + 1)
// runs through the shared runtime for the build's Halide_TARGET.
#include "hl_hello.h"

#include <HalideBuffer.h>
#include <gtest/gtest.h>

#include <cstdint>

namespace {

TEST(HalideSmoke, AddsOne) {
    constexpr int kWidth = 37;
    constexpr int kHeight = 5;
    Halide::Runtime::Buffer<uint16_t, 2> in(kWidth, kHeight);
    Halide::Runtime::Buffer<uint16_t, 2> out(kWidth, kHeight);
    for (int y = 0; y < kHeight; ++y) {
        for (int x = 0; x < kWidth; ++x) {
            const int i = y * kWidth + x;
            in(x, y) = static_cast<uint16_t>(i * 3);
            out(x, y) = 0;
        }
    }

    ASSERT_EQ(hl_hello(in, out), 0);

    for (int y = 0; y < kHeight; ++y) {
        for (int x = 0; x < kWidth; ++x) {
            const int i = y * kWidth + x;
            EXPECT_EQ(out(x, y), i * 3 + 1) << "at (" << x << ", " << y << ")";
        }
    }
}

}  // namespace
